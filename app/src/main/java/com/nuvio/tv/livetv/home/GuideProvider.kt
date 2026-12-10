package com.nuvio.tv.livetv.home

import android.content.ContentProvider
import android.content.ContentValues
import android.content.UriMatcher
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import com.nuvio.tv.livetv.model.LiveChannel
import com.nuvio.tv.livetv.startup.LiveTvStartupEntryPoint
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Live TV fork: a read-only feed of your channels and guide for a TV home screen (NuvioBox Home's
 * Live TV page). It shares only what the guide shows: channel names, numbers, groups, logos, guide
 * ids and listings, never stream addresses or playlist logins. Each channel opens with
 * nuvio://livetv/channel/<key>, so the app's own playlist-to-guide matching decides what plays.
 *
 *  content://<app id>.guide/channels           key, name, number, group_id, group_name, logo, tvg_id, favorite
 *  content://<app id>.guide/programs?from=&to=  channel_key, start, stop, title, episode, category
 *     (optional &channels=key1,key2 or &group=<group id>; times in epoch ms; at most 12 hours)
 *  content://<app id>.guide/profiles           id, name, color, avatar_url, active, locked
 *  content://<app id>.guide/continue?profile=N  kind, title, subtitle, poster, image, progress, link, last_watched
 *     (that profile's own Continue Watching, as the app last saved it; link is an intent: URI)
 *  content://<app id>.guide/sports             id, state, sport, league, start, title, status, away_*, home_*,
 *     channel, mine, link   (games on now and later today, from the Sports hub)
 *
 * Opening any of them with the Intent extra "nuviobox_profile" (or ?nuviobox_profile=N on a
 * nuvio:// link) opens as that profile, without the profile picker, unless it has a PIN.
 *
 * Only the home screens in [ALLOWED] may read it (and this app itself).
 */
class GuideProvider : ContentProvider() {
    private lateinit var matcher: UriMatcher

    override fun onCreate(): Boolean {
        val authority = context!!.packageName + ".guide"
        matcher = UriMatcher(UriMatcher.NO_MATCH).apply {
            addURI(authority, "channels", CHANNELS)
            addURI(authority, "programs", PROGRAMS)
            addURI(authority, "profiles", PROFILES)
            addURI(authority, "continue", CONTINUE)
            addURI(authority, "sports", SPORTS)
        }
        return true
    }

    private fun entry() = EntryPointAccessors.fromApplication(context!!.applicationContext, LiveTvStartupEntryPoint::class.java)

    /** The channels as Live TV shows them (renames, hidden groups and channels left out). */
    private fun visibleChannels(): Pair<List<LiveChannel>, Set<String>> = runBlocking {
        val e = entry()
        val store = e.channelStore()
        if (store.displayChannels.value.isEmpty()) {
            runCatching { e.liveTvRepository().ensureLoaded(updateCheckDelayMs = 60_000) }
            withTimeoutOrNull(12_000) { store.displayChannels.first { it.isNotEmpty() } }
        }
        val user = e.liveTvPreferences().userState.first()
        val shown = store.displayChannels.value.filter {
            it.key !in user.hiddenChannels && it.groupId !in user.hiddenGroups && !user.hidesPlaylistOf(it)
        }
        shown to user.favorites.toHashSet()
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?): Cursor? {
        val caller = callingPackage
        if (caller != null && caller != context!!.packageName && caller !in ALLOWED) throw SecurityException("$caller may not read the guide")
        return when (matcher.match(uri)) {
            CHANNELS -> {
                val (channels, favorites) = visibleChannels()
                MatrixCursor(CHANNEL_COLUMNS, channels.size).apply {
                    channels.forEach { c ->
                        addRow(arrayOf<Any?>(c.key, c.name, c.number, c.groupId, c.group, c.logo, c.tvgId, if (c.key in favorites) 1 else 0))
                    }
                }
            }
            PROGRAMS -> {
                val now = System.currentTimeMillis()
                val from = uri.getQueryParameter("from")?.toLongOrNull() ?: (now - 30 * MINUTE)
                val to = (uri.getQueryParameter("to")?.toLongOrNull() ?: (now + 3 * HOUR)).coerceAtMost(from + 12 * HOUR)
                val (channels, _) = visibleChannels()
                val group = uri.getQueryParameter("group")
                val only = uri.getQueryParameter("channels")?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }?.toSet()
                val keys = channels.asSequence()
                    .filter { group == null || it.groupId == group }
                    .filter { only == null || it.key in only }
                    .map { it.key }.toList()
                val e = entry()
                val shift = runBlocking { e.liveTvPreferences().settings.first().epgOffsetMinutes } * MINUTE
                val listings = if (keys.isEmpty()) emptyMap() else runCatching {
                    e.epgDatabase().range(from - shift, to - shift, light = true, channels = keys)
                }.getOrDefault(emptyMap())
                MatrixCursor(PROGRAM_COLUMNS).apply {
                    keys.forEach { key ->
                        listings[key].orEmpty().forEach { p ->
                            addRow(arrayOf<Any?>(key, p.startMs + shift, p.stopMs + shift, p.title, p.episode, p.category))
                        }
                    }
                }
            }
            PROFILES -> NuvioBoxFeeds.profiles(context!!, entry().profileManager())
            CONTINUE -> NuvioBoxFeeds.continueWatching(context!!, uri.getQueryParameter("profile")?.toIntOrNull()
                ?: entry().profileManager().activeProfileId.value)
            SPORTS -> NuvioBoxFeeds.sports(context!!)
            else -> null
        }
    }

    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException("read only")
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?): Int = throw UnsupportedOperationException("read only")
    override fun delete(uri: Uri, selection: String?, args: Array<out String>?): Int = throw UnsupportedOperationException("read only")

    private companion object {
        /** NuvioBox Home (the NuvioBox TV box's home screen). */
        val ALLOWED = setOf("local.nuviobox.home")
        const val CHANNELS = 1
        const val PROGRAMS = 2
        const val PROFILES = 3
        const val CONTINUE = 4
        const val SPORTS = 5
        const val MINUTE = 60_000L
        const val HOUR = 60 * MINUTE
        val CHANNEL_COLUMNS = arrayOf("key", "name", "number", "group_id", "group_name", "logo", "tvg_id", "favorite")
        val PROGRAM_COLUMNS = arrayOf("channel_key", "start", "stop", "title", "episode", "category")
    }
}
