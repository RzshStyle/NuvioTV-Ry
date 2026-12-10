package com.nuvio.tv.livetv.home

import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.nuvio.tv.MainActivity
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.data.local.CachedInProgressItem
import com.nuvio.tv.data.local.CachedNextUpItem
import com.nuvio.tv.livetv.sports.GameState
import com.nuvio.tv.livetv.sports.Side
import com.nuvio.tv.livetv.sports.SportsCatalog
import com.nuvio.tv.livetv.sports.SportsEntryPoint
import com.nuvio.tv.livetv.sports.teamColor
import androidx.compose.ui.graphics.toArgb
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File

/**
 * Live TV fork: the profile, Continue Watching and Sports parts of [GuideProvider], for NuvioBox
 * Home's "Who's Watching", per-profile Continue Watching row and Sports page.
 */
internal object NuvioBoxFeeds {
    /** Intent extra (or nuvio:// query parameter) naming the profile to open as. */
    const val EXTRA_PROFILE = "nuviobox_profile"

    private val PROFILE_COLUMNS = arrayOf("id", "name", "color", "avatar_url", "active", "locked")
    private val CONTINUE_COLUMNS = arrayOf("kind", "title", "subtitle", "poster", "image", "progress", "link", "last_watched")
    private val SPORTS_COLUMNS = arrayOf(
        "id", "state", "sport", "league", "start", "title", "status",
        "away_name", "away_abbr", "away_logo", "away_color", "away_score",
        "home_name", "home_abbr", "home_logo", "home_color", "home_score",
        "channel", "mine", "link"
    )

    fun profiles(context: Context, pm: ProfileManager): Cursor {
        // A cold start (the app not running): give the saved profile list a moment to load.
        runBlocking { withTimeoutOrNull(3_000) { pm.activeProfileReady.first { it } }; kotlinx.coroutines.delay(200) }
        val list = pm.profiles.value
        val active = pm.activeProfileId.value
        // Which profiles have a PIN: the app's own record of it, kept by ProfileLockMirror when known.
        val locked = context.getSharedPreferences(LOCK_PREFS, Context.MODE_PRIVATE)
        return MatrixCursor(PROFILE_COLUMNS, list.size).apply {
            list.forEach { p ->
                addRow(arrayOf<Any?>(p.id, p.name, p.avatarColorHex, p.avatarUrl?.takeIf { it.isNotBlank() },
                    if (p.id == active) 1 else 0, if (locked.getBoolean("p${p.id}", false)) 1 else 0))
            }
        }
    }

    const val LOCK_PREFS = "nuviobox_profile_locks"

    /** Remembers which profiles have a PIN, so the Home can say so (and never skips the PIN). */
    fun rememberLocks(context: Context, locks: Map<Int, Boolean>) {
        val e = context.getSharedPreferences(LOCK_PREFS, Context.MODE_PRIVATE).edit().clear()
        locks.forEach { (id, on) -> e.putBoolean("p$id", on) }
        e.apply()
    }

    fun continueWatching(context: Context, profile: Int): Cursor {
        val dir = File(context.filesDir, "cw_enrichment")
        val gson = Gson()
        val inProgress: List<CachedInProgressItem> = runCatching {
            gson.fromJson<List<CachedInProgressItem>>(File(dir, "inprogress_$profile.json").readText(),
                object : TypeToken<List<CachedInProgressItem>>() {}.type)
        }.getOrNull().orEmpty().filter { runCatching { it.contentId.isNotEmpty() && it.name.isNotEmpty() }.getOrDefault(false) }
        val nextUp: List<CachedNextUpItem> = runCatching {
            gson.fromJson<List<CachedNextUpItem>>(File(dir, "nextup_$profile.json").readText(),
                object : TypeToken<List<CachedNextUpItem>>() {}.type)
        }.getOrNull().orEmpty().filter { runCatching { it.contentId.isNotEmpty() && it.name.isNotEmpty() && it.hasAired }.getOrDefault(false) }

        data class Row(val kind: String, val title: String, val subtitle: String?, val poster: String?, val image: String?,
                       val progress: Int, val link: String, val at: Long)
        fun ep(season: Int?, episode: Int?, title: String?): String? =
            if (season != null && episode != null && season >= 0 && episode >= 0)
                "S$season E$episode" + (title?.takeIf { it.isNotBlank() }?.let { " · $it" } ?: "")
            else title
        val rows = ArrayList<Row>()
        val seen = HashSet<String>()
        inProgress.sortedByDescending { it.lastWatched }.forEach { it ->
            if (!seen.add(it.contentId)) return@forEach
            val pct = it.progressPercent?.toInt() ?: if (it.duration > 0) (it.position * 100 / it.duration).toInt() else 0
            val left = if (it.duration > 0) ((it.duration - it.position) / 60_000L).coerceAtLeast(1) else 0
            val sub = listOfNotNull(ep(it.season, it.episode, null), if (left > 0) "$left min left" else null).joinToString(" · ")
            rows += Row("resume", it.name, sub.ifBlank { null }, it.poster, it.episodeThumbnail ?: it.backdrop ?: it.poster,
                pct.coerceIn(0, 100), playLink(context, profile, it.contentId, it.contentType, it.videoId, it.name, it.poster,
                    it.backdrop, it.logo, it.season, it.episode, it.episodeTitle), it.lastWatched)
        }
        nextUp.sortedByDescending { it.sortTimestamp }.forEach { it ->
            if (!seen.add(it.contentId)) return@forEach
            rows += Row("next", it.name, ep(it.season, it.episode, "Next episode"), it.poster, it.thumbnail ?: it.backdrop ?: it.poster,
                0, playLink(context, profile, it.contentId, it.contentType, it.videoId, it.name, it.poster, it.backdrop, it.logo,
                    it.season, it.episode, it.episodeTitle), it.lastWatched)
        }
        return MatrixCursor(CONTINUE_COLUMNS).apply {
            rows.sortedByDescending { it.at }.take(20).forEach { r ->
                addRow(arrayOf<Any?>(r.kind, r.title, r.subtitle, r.poster, r.image, r.progress, r.link, r.at))
            }
        }
    }

    /** The same "play from where you were" intent the app's own Continue Watching launcher row uses. */
    private fun playLink(context: Context, profile: Int, contentId: String, contentType: String, videoId: String, name: String,
                         poster: String?, backdrop: String?, logo: String?, season: Int?, episode: Int?, episodeTitle: String?): String =
        Intent(context, MainActivity::class.java).apply {
            action = Intent.ACTION_VIEW
            putExtra("contentId", contentId)
            putExtra("contentType", contentType)
            putExtra("videoId", videoId)
            putExtra("name", name)
            putExtra("poster", poster)
            putExtra("backdrop", backdrop)
            putExtra("logo", logo)
            season?.let { putExtra("season", it) }
            episode?.let { putExtra("episode", it) }
            episodeTitle?.let { putExtra("episodeTitle", it) }
            putExtra("launchMode", "stream")
            putExtra(EXTRA_PROFILE, profile)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }.toUri(Intent.URI_INTENT_SCHEME)

    fun sports(context: Context): Cursor {
        val repo = EntryPointAccessors.fromApplication(context.applicationContext, SportsEntryPoint::class.java).sportsRepository()
        repo.start()
        if (repo.known.value.isEmpty()) runBlocking { withTimeoutOrNull(10_000) { repo.known.first { it.isNotEmpty() } } }
        val now = System.currentTimeMillis()
        val endOfDay = java.util.Calendar.getInstance().apply {
            set(java.util.Calendar.HOUR_OF_DAY, 23); set(java.util.Calendar.MINUTE, 59); set(java.util.Calendar.SECOND, 59)
        }.timeInMillis.coerceAtLeast(now + 6 * 3600_000L)
        val follows = repo.follows.value
        val matches = repo.matches.value
        val games = repo.known.value.filter {
            it.state == GameState.LIVE || (it.state == GameState.PRE && it.hasTime && it.startMs in (now - 3600_000L)..endOfDay)
        }
        fun mine(ev: com.nuvio.tv.livetv.sports.SportsEvent) = ev.sides.any { follows.followsTeam(ev.leagueId, it.team.id) }
        val sorted = games.sortedWith(compareBy({ if (it.state == GameState.LIVE) 0 else 1 }, { if (mine(it)) 0 else 1 }, { it.startMs })).take(60)
        fun side(s: Side?): List<Any?> = if (s == null) listOf(null, null, null, null, null) else listOf(
            s.team.name.ifBlank { s.team.fullName }, s.team.abbr, s.team.logo,
            s.team.takeIf { it.color != null || it.altColor != null }?.let { teamColor(it).copy(alpha = 1f).toArgb() },
            s.score
        )
        return MatrixCursor(SPORTS_COLUMNS).apply {
            sorted.forEach { ev ->
                val league = SportsCatalog.league(ev.leagueId)
                val channel = matches[ev.id]?.firstOrNull()?.channel?.name
                addRow((listOf<Any?>(ev.id, ev.state.name.lowercase(), league?.sport?.label, league?.name, ev.startMs, ev.title, ev.status) +
                    side(ev.away) + side(ev.home) +
                    listOf(channel, if (mine(ev)) 1 else 0, "nuvio://livetv/game/" + Uri.encode(ev.id))).toTypedArray())
            }
        }
    }
}
