package com.nuvio.tv.ui.screens.player

import android.content.Context
import android.media.MediaCodecList
import android.util.AttributeSet
import android.util.Log
import android.util.TypedValue
import android.view.SurfaceHolder
import com.nuvio.tv.data.local.MpvHardwareDecodeMode
import com.nuvio.tv.data.local.SubtitleStyleSettings
import `is`.xyz.mpv.MPV
import `is`.xyz.mpv.MPVNode
import `is`.xyz.mpv.Utils
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToLong

internal const val MPV_TRACK_LIST_PROPERTY = "track-list"
internal const val MPV_SID_PROPERTY = "sid"
internal const val MPV_SUB_TEXT_PROPERTY = "sub-text"
private const val MPV_TEXT_OUTLINE_SIZE_PER_WIDTH = 0.5
private val MPV_STYLED_SUBTITLE_CODECS = setOf(
    "subrip", "srt", "webvtt", "text", "mov_text", "microdvd", "mpl2", "subviewer", "subviewer1", "sami", "realtext"
)

class NuvioMpvSurfaceView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : NuvioBaseMpvView(context, attrs) {

    @Volatile
    private var initialized = false
    @Volatile
    private var observed = MpvPropertyCache()
    private val playbackFailure = AtomicReference<String?>(null)
    private val failureObserver = object : MPV.EventObserver {
        override fun event(eventId: Int, data: MPVNode) {
            if (eventId == MPV.mpvEvent.MPV_EVENT_END_FILE) {
                mpvPlaybackFailure(data)?.let(playbackFailure::set)
            }
        }
        override fun eventProperty(property: String) = Unit
        override fun eventProperty(property: String, value: Long) = Unit
        override fun eventProperty(property: String, value: Boolean) = Unit
        override fun eventProperty(property: String, value: String) = Unit
        override fun eventProperty(property: String, value: Double) = Unit
        override fun eventProperty(property: String, value: MPVNode) = Unit
    }

    fun consumePlaybackFailure(): String? = playbackFailure.getAndSet(null)
    private var hasQueuedInitialMedia = false
    private var lastMediaRequestKey: String? = null
    private var pendingInitialMediaUrl: String? = null
    private var pendingInitialStartOption: String? = null
    private var deferredLoadUntilSurface: Boolean = false
    private var requestedMediaUrl: String? = null
    private var pathAtMediaRequest: String? = null
    private var hardwareDecodeMode: MpvHardwareDecodeMode = MpvHardwareDecodeMode.AUTO_SAFE
    private var hi10pGnextSoftwareFallbackActive = false
    private var appliedHi10pGnextSoftwareFallback: Boolean? = null
    @Volatile
    private var cachedTrackList: MpvTrackListCache? = null
    private var currentAspectMode: AspectMode = AspectMode.ORIGINAL
    private var pendingAspectRetryCount = 0
    private var styledSubtitlesEnabled = false
    private var lastAppliedSubtitleStyle: SubtitleStyleSettings = SubtitleStyleSettings()
    private var lastAppliedAssSubtitleStyle: SubtitleStyleSettings =
        SubtitleStyleSettings(size = SubtitleStyleSettings.ASS_SIZE_DEFAULT)
    private var appliedStyleIsAss: Boolean? = null
    private var appliedAssOverride: String? = null
    private var appliedAssBold: Boolean? = null
    private var appliedSubPos: Double? = null
    private var appliedSubMarginY: Int? = null
    private val aspectReapplyRunnable = Runnable {
        applyAspectModeInternal(currentAspectMode, allowRetry = true)
    }

    fun ensureInitialized() {
        if (initialized) return
        Utils.copyAssets(context)
        observed = MpvPropertyCache().also { mpv.addObserver(it) }
        initialize(
            configDir = context.filesDir.path,
            cacheDir = context.cacheDir.path
        )
        initialized = true
        mpv.addObserver(failureObserver)
    }

    private var vpnProxy: String? = null
    private var originalHttpProxy: String? = null
    fun applyVpnProxy(address: String?) {
        ensureInitialized()
        if (vpnProxy == null && address != null) originalHttpProxy = mpv.getPropertyString("options/http-proxy") ?: ""
        if (vpnProxy != address) {
            val expected = address ?: originalHttpProxy.orEmpty()
            mpv.setPropertyString("options/http-proxy", expected)
            check(mpv.getPropertyString("options/http-proxy").orEmpty() == expected) { "Playback VPN proxy could not be applied." }
            vpnProxy = address
            lastMediaRequestKey = null
        }
    }

    fun setMedia(url: String, headers: Map<String, String>, startPositionMs: Long = 0L) {
        playbackFailure.set(null)
        ensureInitialized()
        val requestKey = buildMediaRequestKey(url = url, headers = headers) +
            "#start=${startPositionMs.coerceAtLeast(0L)}"
        if (hasQueuedInitialMedia && requestKey == lastMediaRequestKey) {
            return
        }
        applyHeaders(headers)
        markMediaRequested(url)
        val startOption = startPositionMs
            .takeIf { it > 0L }
            ?.let {
                buildList {
                    add(String.format(Locale.US, "start=+%.3f", it / 1000.0))
                    // Avoid decoding forward from a distant keyframe before showing resumed Hi10P video.
                    if (hi10pGnextSoftwareFallbackActive) add("hr-seek=no")
                }.joinToString(",")
            }
        if (startOption != null && holder.surface?.isValid == true) {
            ensureSurfaceAttachedIfAlreadyAvailable()
            loadFileWithOptions(url, startOption)
            hasQueuedInitialMedia = true
            pendingInitialMediaUrl = null
            pendingInitialStartOption = null
            deferredLoadUntilSurface = false
        } else if (startOption != null) {
            pendingInitialMediaUrl = url
            pendingInitialStartOption = startOption
            deferredLoadUntilSurface = true
            hasQueuedInitialMedia = true
        } else if (hasQueuedInitialMedia) {
            pendingInitialMediaUrl = null
            pendingInitialStartOption = null
            if (holder.surface?.isValid == true) {
                ensureSurfaceAttachedIfAlreadyAvailable()
                mpv.command("loadfile", url, "replace")
                deferredLoadUntilSurface = false
            } else {
                playFile(url)
                deferredLoadUntilSurface = true
            }
        } else {
            pendingInitialMediaUrl = null
            pendingInitialStartOption = null
            playFile(url)
            ensureSurfaceAttachedIfAlreadyAvailable()
            deferredLoadUntilSurface = holder.surface?.isValid != true
            hasQueuedInitialMedia = true
        }
        lastMediaRequestKey = requestKey
        applyDefaultTrackSelectionForNewLoad()
        scheduleAspectModeRefresh(resetRetryCount = true)
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        super.surfaceCreated(holder)
        deferredLoadUntilSurface = false
        val url = pendingInitialMediaUrl ?: return
        val startOption = pendingInitialStartOption
        pendingInitialMediaUrl = null
        pendingInitialStartOption = null
        if (startOption != null) {
            loadFileWithOptions(url, startOption)
        } else {
            mpv.command("loadfile", url, "replace")
        }
    }

    /**
     * mpv's `loadfile` signature is `<url> [<flags> [<index> [<options>]]]`, so the per-file option
     * list belongs in the fifth argument. Passing it where `<index>` is expected makes mpv reject
     * the whole command and stay idle, i.e. resuming at a position would never load the file.
     */
    private fun loadFileWithOptions(url: String, options: String) {
        mpv.command("loadfile", url, "replace", LOADFILE_DEFAULT_INDEX, options)
    }

    fun setMediaUsingLoadfile(url: String, headers: Map<String, String>) {
        ensureInitialized()
        val requestKey = buildMediaRequestKey(url = url, headers = headers)
        applyHeaders(headers)
        markMediaRequested(url)
        pendingInitialMediaUrl = null
        pendingInitialStartOption = null
        if (holder.surface?.isValid == true) {
            ensureSurfaceAttachedIfAlreadyAvailable()
            mpv.command("loadfile", url, "replace")
            deferredLoadUntilSurface = false
        } else {
            playFile(url)
            deferredLoadUntilSurface = true
        }
        hasQueuedInitialMedia = true
        lastMediaRequestKey = requestKey
        applyDefaultTrackSelectionForNewLoad()
        scheduleAspectModeRefresh(resetRetryCount = true)
    }

    private fun ensureSurfaceAttachedIfAlreadyAvailable() {
        if (!initialized) return
        val currentHolder = holder
        val currentSurface = currentHolder.surface ?: return
        if (!currentSurface.isValid) return
        runCatching {
            // Some fallback transitions initialize mpv after the Surface is already alive.
            // In that path, SurfaceHolder callback may not fire again, so force attach.
            surfaceCreated(currentHolder)
        }.onFailure {
            Log.w(TAG, "Failed to force MPV surface attach: ${it.message}")
        }
    }

    private fun applyDefaultTrackSelectionForNewLoad() {
        runCatching {
            // Let mpv choose the default streams for every new media load.
            mpv.setPropertyString("aid", "auto")
            mpv.setPropertyString("sid", "auto")
            mpv.setPropertyBoolean("sub-visibility", !styledSubtitlesEnabled)
        }.onFailure {
            Log.w(TAG, "Failed to reset default A/V track selection: ${it.message}")
        }
    }

    /** Runs [action] on mpv now, or once its core answers again, so a stuck mpv never holds up the caller. */
    private fun withMpv(action: (MPV) -> Unit) {
        if (!initialized) return
        val instance = mpv
        coreGate?.run { action(instance) }
    }

    /** False while mpv's core gives no answer: calls that wait for a result are skipped then. */
    fun isResponsive(): Boolean = initialized && coreGate?.isResponsive() == true

    /** True once mpv's core has given no answer for [MpvCoreGate.STUCK_TIMEOUT_MS]. Never waits. */
    fun isCoreStuck(): Boolean =
        initialized && (coreGate?.unresponsiveMs() ?: 0L) >= MpvCoreGate.STUCK_TIMEOUT_MS

    fun isIdleActive(): Boolean = initialized && observed.boolean("idle-active") == true

    /** Reads that wait for mpv many times over run here, off the main thread. */
    suspend fun <T> readOffMainThread(read: (MPV) -> T): T? {
        if (!initialized) return null
        // [read] keeps to this instance: the view may already have moved on to a new one.
        val instance = mpv
        val executor = coreGate?.executor?.takeIf { !it.isShutdown } ?: return null
        return withContext(executor.asCoroutineDispatcher()) { if (initialized) read(instance) else null }
    }

    fun setPaused(paused: Boolean) {
        if (!initialized) return
        observed.put("pause", paused)
        withMpv { it.setPropertyBoolean("pause", paused) }
    }

    fun isPlayingNow(): Boolean {
        if (!initialized) return false
        return observed.boolean("pause") == false
    }

    fun isPausedForCacheNow(): Boolean {
        if (!initialized) return false
        return observed.boolean("paused-for-cache") == true
    }

    fun demuxerCacheDurationSec(): Double {
        if (!initialized) return 0.0
        return observed.double("demuxer-cache-duration") ?: 0.0
    }

    fun isCoreIdleNow(): Boolean {
        if (!initialized) return false
        return observed.boolean("core-idle") == true
    }

    fun markMediaRequested(url: String) {
        val path = if (initialized) observed.string("path") else null
        pathAtMediaRequest = mpvPathBaselineForRequest(url, requestedMediaUrl, pathAtMediaRequest, path)
        requestedMediaUrl = url
    }

    val hasPendingInitialMedia: Boolean
        get() = pendingInitialMediaUrl != null || deferredLoadUntilSurface

    /** False while mpv still reports the path recorded at the last media request. */
    fun isPositionFromRequestedMedia(): Boolean {
        if (!initialized) return false
        return isMpvPositionFromMediaRequest(
            requestedUrl = requestedMediaUrl,
            pathAtRequest = pathAtMediaRequest,
            currentPath = observed.string("path")
        )
    }

    fun isEofReached(): Boolean {
        if (!initialized) return false
        return observed.boolean("eof-reached") == true
    }

    fun seekToMs(positionMs: Long) {
        if (!initialized) return
        val seconds = (positionMs.coerceAtLeast(0L) / 1000.0)
        observed.put(MPV_TIME_POS_PROPERTY, seconds)
        withMpv { it.setPropertyDouble("time-pos", seconds) }
    }

    /** Exact even when the file was loaded with `hr-seek=no`, where [seekToMs] lands on a keyframe. */
    fun seekToMsExact(positionMs: Long) {
        if (!initialized) return
        val seconds = String.format(Locale.US, "%.3f", positionMs.coerceAtLeast(0L) / 1000.0)
        observed.put(MPV_TIME_POS_PROPERTY, positionMs.coerceAtLeast(0L) / 1000.0)
        withMpv { it.command("seek", seconds, "absolute+exact") }
    }

    fun currentSubtitleText(): String? {
        if (!initialized) return null
        return observed.string(MPV_SUB_TEXT_PROPERTY)
    }

    fun syncStyledSubtitles(enabled: Boolean): String? {
        styledSubtitlesEnabled = enabled
        if (!isResponsive()) return null
        return runCatching {
            val codec = mpv.getPropertyString("current-tracks/sub/codec")?.lowercase(Locale.US)
            val isAss = isAssSubtitleCodec(codec)
            if (appliedStyleIsAss != isAss) {
                applySubtitleStyleForCodec(codec)
            } else {
                applyAssSubtitleOverride(isAss, if (isAss) lastAppliedAssSubtitleStyle else lastAppliedSubtitleStyle)
            }
            val styled = enabled && codec != null && codec in MPV_STYLED_SUBTITLE_CODECS
            val sid = mpv.getPropertyString(MPV_SID_PROPERTY)
            if (sid != null && sid != "no" && sid != "false") {
                mpv.setPropertyBoolean("sub-visibility", !styled)
            }
            if (styled) mpv.getPropertyString("sub-text/ass") ?: mpv.getPropertyString(MPV_SUB_TEXT_PROPERTY) else null
        }.getOrNull()
    }

    fun currentPositionMs(): Long {
        if (!initialized) return 0L
        val timePos = observed.double(MPV_TIME_POS_PROPERTY) ?: 0.0
        val seconds = mpvPlaybackPositionSec(
            timePosSec = timePos,
            audioPtsSec = observed.double("audio-pts"),
            seeking = observed.boolean("seeking") == true,
            audioDelaySec = observed.double("audio-delay") ?: 0.0
        )
        return (seconds * 1000.0).roundToLong().coerceAtLeast(0L)
    }

    fun durationMs(): Long {
        if (!initialized) return 0L
        val seconds = observed.double("duration/full") ?: 0.0
        return (seconds * 1000.0).roundToLong().coerceAtLeast(0L)
    }

    /** Live HLS/DASH in mpv is typically reported as not seekable. VOD HLS is seekable. */
    fun isLiveStreamNow(): Boolean {
        if (!initialized) return false
        return observed.boolean("seekable") == false
    }

    fun hasVideoTrackSelectedNow(): Boolean {
        if (!initialized) return false
        val vid = observed.string("vid")?.trim()
        return !vid.isNullOrBlank() && !vid.equals("no", ignoreCase = true)
    }

    fun setPlaybackSpeed(speed: Float) {
        if (!initialized) return
        withMpv { it.setPropertyDouble("speed", speed.toDouble()) }
    }

    fun applyAudioAmplificationDb(db: Int) {
        if (!initialized) return
        val clampedDb = db.coerceIn(AUDIO_AMPLIFICATION_MIN_DB, AUDIO_AMPLIFICATION_MAX_DB)
        val linearScale = 10.0.pow(clampedDb / 20.0)
        val targetVolumePercent = (100.0 * linearScale).coerceIn(0.0, MPV_MAX_VOLUME_PERCENT)
        runCatching {
            withMpv { it.setPropertyDouble("volume", targetVolumePercent) }
        }.onFailure {
            Log.w(TAG, "Failed to apply audio amplification on mpv (db=$clampedDb): ${it.message}")
        }
    }

    fun applyAudioLanguagePreferences(languages: List<String>) {
        if (!initialized) return
        val normalized = languages
            .mapNotNull { language ->
                language.trim().takeIf { it.isNotBlank() }
            }
            .distinct()
        runCatching {
            // Empty value resets language preference back to default behavior.
            withMpv {
                it.setPropertyString("alang", normalized.joinToString(","))
                // Re-run automatic audio selection with the latest preferences.
                it.setPropertyString("aid", "auto")
            }
        }.onFailure {
            Log.w(TAG, "Failed to set audio language preference: ${it.message}")
        }
    }

    fun applyHardwareDecodeMode(mode: MpvHardwareDecodeMode) {
        hardwareDecodeMode = mode
        if (!initialized || hi10pGnextSoftwareFallbackActive) return
        runCatching {
            withMpv { it.setPropertyString("hwdec", mode.toMpvHwdecValue()) }
        }.onFailure {
            Log.w(TAG, "Failed to apply mpv hardware decode mode ($mode): ${it.message}")
        }
    }

    fun applyHi10pGnextSoftwareFallback(active: Boolean) {
        hi10pGnextSoftwareFallbackActive = active
        if (!initialized || appliedHi10pGnextSoftwareFallback == active) return
        runCatching {
            val videoOutput = if (active) MPV_VIDEO_OUTPUT_GPU_NEXT else MPV_VIDEO_OUTPUT_GPU
            val hardwareDecoder = if (active) MPV_HWDEC_DISABLED else hardwareDecodeMode.toMpvHwdecValue()
            setVo(videoOutput)
            mpv.setPropertyString("vo", videoOutput)
            mpv.setPropertyString("hwdec", hardwareDecoder)
            appliedHi10pGnextSoftwareFallback = active
        }.onFailure {
            Log.w(TAG, "Failed to apply mpv Hi10P G-NEXT SW fallback (active=$active): ${it.message}")
        }
    }

    fun setSubtitleDelayMs(delayMs: Int) {
        if (!initialized) return
        runCatching {
            withMpv { it.setPropertyDouble("sub-delay", delayMs / 1000.0) }
        }.onFailure {
            Log.w(TAG, "Failed to set subtitle delay on mpv: ${it.message}")
        }
    }

    fun setAudioDelayMs(delayMs: Int) {
        if (!initialized) return
        runCatching {
            withMpv { it.setPropertyDouble("audio-delay", audioDelayMsToSeconds(delayMs)) }
        }.onFailure {
            Log.w(TAG, "Failed to set audio delay on mpv (delayMs=$delayMs): ${it.message}")
        }
    }

    /**
     * Bluetooth A2DP/LE cannot carry encoded passthrough. Force a stereo PCM mix.
     * Mid-session route changes pass [reloadOutput] so AudioTrack follows the new device
     * without restarting video.
     */
    fun applyBluetoothAudioRoute(isBluetooth: Boolean, reloadOutput: Boolean = false) {
        if (!isResponsive()) return
        val wasPaused = !isPlayingNow()
        runCatching {
            mpv.setPropertyString("audio-channels", MpvBluetoothAudioPolicy.audioChannels(isBluetooth))
            if (MpvBluetoothAudioPolicy.shouldClearAudioSpdif(isBluetooth)) {
                mpv.setPropertyString("audio-spdif", "")
            }
            if (reloadOutput) {
                reloadAudioOutput()
                if (wasPaused) {
                    mpv.setPropertyBoolean("pause", true)
                }
            }
        }.onFailure {
            Log.w(TAG, "Failed to apply bluetooth audio route on mpv (bt=$isBluetooth): ${it.message}")
        }
    }

    private fun reloadAudioOutput() {
        val reloaded = runCatching {
            mpv.command("ao-reload")
            true
        }.getOrDefault(false)
        if (reloaded) return
        val aid = mpv.getPropertyString("aid")
        if (!aid.isNullOrBlank() && !aid.equals("no", ignoreCase = true)) {
            runCatching { mpv.setPropertyString("aid", aid) }
        }
    }

    fun applyAspectMode(mode: AspectMode) {
        currentAspectMode = mode
        pendingAspectRetryCount = 0
        removeCallbacks(aspectReapplyRunnable)
        applyAspectModeInternal(mode, allowRetry = true)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w == oldw && h == oldh) return
        pendingAspectRetryCount = 0
        removeCallbacks(aspectReapplyRunnable)
        post {
            applyAspectModeInternal(currentAspectMode, allowRetry = true)
        }
    }

    private fun applyAspectModeInternal(mode: AspectMode, allowRetry: Boolean) {
        val viewAspect = readViewAspectRatio(width, height)
        val videoAspect = readVideoAspectRatio()
        val scale = resolveAspectScale(
            mode = mode,
            viewAspect = viewAspect,
            videoAspect = videoAspect
        )
        scaleX = scale.scaleX
        scaleY = scale.scaleY
        if (
            allowRetry &&
            aspectModeNeedsVideoAspect(mode) &&
            (viewAspect <= 0f || videoAspect == null || videoAspect <= 0f)
        ) {
            scheduleAspectModeRefresh(resetRetryCount = false)
        }
    }

    private fun scheduleAspectModeRefresh(resetRetryCount: Boolean) {
        if (resetRetryCount) {
            pendingAspectRetryCount = 0
        }
        removeCallbacks(aspectReapplyRunnable)
        if (pendingAspectRetryCount >= MAX_ASPECT_RETRY_COUNT) {
            return
        }
        val delayMs = if (pendingAspectRetryCount == 0) 0L else ASPECT_RETRY_DELAY_MS
        pendingAspectRetryCount += 1
        postDelayed(aspectReapplyRunnable, delayMs)
    }

    var subtitleLiftFraction: Double = 0.0

    fun applySubtitleStyle(style: SubtitleStyleSettings, assStyle: SubtitleStyleSettings) {
        lastAppliedSubtitleStyle = style
        lastAppliedAssSubtitleStyle = assStyle
        if (!isResponsive()) return
        runCatching {
            applySubtitleStyleForCodec(mpv.getPropertyString("current-tracks/sub/codec")?.lowercase(Locale.US))
        }.onFailure {
            Log.w(TAG, "Failed to apply subtitle style on mpv: ${it.message}")
        }
    }

    private fun isAssSubtitleCodec(codec: String?): Boolean =
        codec == "ass" || codec == "ssa" || (codec.isNullOrEmpty() && isAssOrSsaSubtitleSelectedNow())

    private fun applySubtitleStyleForCodec(codec: String?) {
        val isAss = isAssSubtitleCodec(codec)
        val style = if (isAss) lastAppliedAssSubtitleStyle else lastAppliedSubtitleStyle
        val scale = subtitleScale(style)
        val outlineSize = when {
            !style.outlineEnabled -> 0.0
            isAss -> style.outlineWidth.coerceIn(1, 6).toDouble()
            else -> style.outlineWidth * MPV_TEXT_OUTLINE_SIZE_PER_WIDTH
        }
        val backgroundAlpha = (style.backgroundColor ushr 24) and 0xFF
        val borderStyle = if (backgroundAlpha > 0) "background-box" else "outline-and-shadow"
        // In background-box mode, sub-shadow-offset controls the box padding/margin
        val shadowOffset = if (backgroundAlpha > 0) 5.0 else 0.0

        mpv.setPropertyDouble("sub-scale", scale)
        mpv.setPropertyBoolean("sub-bold", style.bold)
        mpv.setPropertyDouble("sub-outline-size", outlineSize)
        mpv.setPropertyDouble("sub-shadow-offset", shadowOffset)
        mpv.setPropertyString("sub-border-style", borderStyle)
        mpv.setPropertyString("sub-color", toMpvColor(style.textColor))
        mpv.setPropertyString("sub-back-color", toMpvColor(style.backgroundColor))
        mpv.setPropertyString("sub-outline-color", toMpvColor(style.outlineColor))
        mpv.setPropertyBoolean("sub-filter-sdh", style.stripSdh)
        mpv.setPropertyBoolean("sub-filter-sdh-harder", style.stripSdh)
        applyAssSubtitleOverride(isAss, style)
        appliedStyleIsAss = isAss
    }

    private fun applyAssSubtitleOverride(isAss: Boolean, style: SubtitleStyleSettings) {
        val scale = subtitleScale(style)
        val assOverride = when {
            !isAss -> "no"
            style.customizeAss -> "force"
            abs(scale - 1.0) > 0.001 -> "scale"
            else -> "no"
        }
        if (appliedAssOverride != assOverride) {
            mpv.setPropertyString("sub-ass-override", assOverride)
            appliedAssOverride = assOverride
        }
        val clampedOffset = style.verticalOffset.coerceIn(
            SUBTITLE_VERTICAL_OFFSET_MIN,
            SUBTITLE_VERTICAL_OFFSET_MAX
        )
        val normalizedOffset = (clampedOffset - SUBTITLE_VERTICAL_OFFSET_MIN).toDouble() /
            (SUBTITLE_VERTICAL_OFFSET_MAX - SUBTITLE_VERTICAL_OFFSET_MIN).toDouble()
        val subPos = MPV_SUB_POS_AT_BOTTOM -
            (normalizedOffset * (MPV_SUB_POS_AT_BOTTOM - MPV_SUB_POS_AT_TOP))
        val liftedSubPos = if (subtitleLiftFraction > 0.0) {
            minOf(subPos, 100.0 * (1.0 - subtitleLiftFraction))
        } else {
            subPos
        }
        val targetSubPos = if (assOverride == "scale") 100.0 else liftedSubPos
        if (appliedSubPos != targetSubPos) {
            mpv.setPropertyDouble("sub-pos", targetSubPos)
            appliedSubPos = targetSubPos
        }
        val subMarginY = (MPV_SUB_MARGIN_Y_MIN +
            (normalizedOffset * (MPV_SUB_MARGIN_Y_MAX - MPV_SUB_MARGIN_Y_MIN))).toInt()
        val targetSubMarginY = if (assOverride == "scale") 0 else subMarginY
        if (appliedSubMarginY != targetSubMarginY) {
            mpv.setPropertyInt("sub-margin-y", targetSubMarginY)
            appliedSubMarginY = targetSubMarginY
        }
        val assBold = style.bold.takeIf { assOverride == "force" }
        if (appliedAssBold != assBold) {
            if (assBold == null) {
                mpv.command("change-list", "sub-ass-style-overrides", "clr", "")
            } else {
                mpv.command("change-list", "sub-ass-style-overrides", "set", if (assBold) "Bold=1" else "Bold=0")
            }
            appliedAssBold = assBold
        }
    }

    fun readPlayerMediaInfo(): PlayerMediaInfo? {
        if (!isResponsive()) return null
        return mpvMediaInfo { name ->
            runCatching { mpv.getPropertyString(name) }.getOrNull()?.trim()?.takeIf { it.isNotBlank() }
        }
    }

    /** True for PQ/HLG video, false for any other transfer, null until mpv knows the video params. */
    fun readVideoIsHdr(): Boolean? {
        if (!initialized) return null
        val gamma = observed.string("video-params/gamma")
            ?.trim()
            ?.lowercase(Locale.ROOT)
            ?.takeIf { it.isNotBlank() }
            ?: return null
        return gamma == "pq" || gamma == "hlg"
    }

    internal fun subtitleTextMetrics(style: SubtitleStyleSettings): SubtitleTextMetrics? {
        if (width <= 0 || height <= 0 || !isResponsive() || isAssOrSsaSubtitleSelectedNow()) return null
        val fontSize = mpv.getPropertyDouble("sub-font-size") ?: return null
        val unitPx = height / MPV_SUBTITLE_REFERENCE_HEIGHT
        val textSizePx = if (style.usesStyledRenderer) {
            TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_SP,
                SUBTITLE_BASE_TEXT_SP * (style.size / 100f),
                resources.displayMetrics
            )
        } else {
            (fontSize * subtitleScale(style)).toFloat() * unitPx
        }
        val marginXPx = (mpv.getPropertyInt("sub-margin-x") ?: MPV_SUBTITLE_DEFAULT_MARGIN_X) * unitPx
        val location = IntArray(2)
        getLocationInWindow(location)
        return SubtitleTextMetrics(
            textSizePx = textSizePx,
            bold = style.bold,
            scaleX = 1f,
            innerPaddingPx = textSizePx * MPV_SUBTITLE_INNER_PADDING_RATIO,
            wrapWidthPx = (width - marginXPx * 2f).coerceAtLeast(0f),
            centerXPx = location[0] + width / 2f
        )
    }

    private fun subtitleScale(style: SubtitleStyleSettings): Double = (style.size / 100.0).coerceIn(0.5, 3.0)

    private fun isAssOrSsaSubtitleSelectedNow(): Boolean {
        if (!initialized) return false
        val trackCount = mpv.getPropertyInt("track-list/count") ?: return false
        if (trackCount <= 0) return false

        val selectedSubtitleId = mpv.getPropertyString("sid")?.toIntOrNull()
            ?: mpv.getPropertyInt("current-tracks/sub/id")

        for (i in 0 until trackCount) {
            val type = mpv.getPropertyString("track-list/$i/type")?.lowercase(Locale.US) ?: continue
            if (type != "sub") continue

            val isSelectedByFlag = mpv.getPropertyBoolean("track-list/$i/selected") == true
            val trackId = mpv.getPropertyInt("track-list/$i/id")
            val isSelected = isSelectedByFlag || (selectedSubtitleId != null && trackId == selectedSubtitleId)
            if (!isSelected) continue

            val codec = mpv.getPropertyString("track-list/$i/codec")
                ?.trim()
                ?.lowercase(Locale.US)
                ?: return false
            return codec.contains("ass") || codec.contains("ssa")
        }
        return false
    }

    fun selectAudioTrackById(trackId: Int): Boolean {
        if (!isResponsive()) return false
        return runCatching {
            mpv.setPropertyInt("aid", trackId)
            true
        }.getOrElse {
            Log.w(TAG, "Failed to select audio track id=$trackId: ${it.message}")
            false
        }
    }

    fun selectSubtitleTrackById(trackId: Int): Boolean {
        if (!isResponsive()) return false
        return runCatching {
            mpv.setPropertyBoolean("sub-visibility", !styledSubtitlesEnabled)
            mpv.setPropertyInt("sid", trackId)
            true
        }.getOrElse {
            Log.w(TAG, "Failed to select subtitle track id=$trackId: ${it.message}")
            false
        }
    }

    fun disableSubtitles(): Boolean {
        if (!isResponsive()) return false
        return runCatching {
            mpv.setPropertyString("sid", "no")
            mpv.setPropertyBoolean("sub-visibility", false)
            true
        }.getOrElse {
            Log.w(TAG, "Failed to disable subtitles: ${it.message}")
            false
        }
    }

    fun addAndSelectExternalSubtitle(
        url: String,
        title: String? = null,
        language: String? = null
    ): Boolean {
        if (url.isBlank() || !isResponsive()) return false
        return runCatching {
            // "cached" avoids duplicate re-loads for the same external subtitle.
            val safeTitle = title?.takeIf { it.isNotBlank() }
            val safeLanguage = language?.takeIf { it.isNotBlank() }
            when {
                safeTitle != null && safeLanguage != null ->
                    mpv.command("sub-add", url, "cached", safeTitle, safeLanguage)
                safeTitle != null ->
                    mpv.command("sub-add", url, "cached", safeTitle)
                else ->
                    mpv.command("sub-add", url, "cached")
            }
            mpv.setPropertyBoolean("sub-visibility", !styledSubtitlesEnabled)
            true
        }.getOrElse {
            Log.w(TAG, "Failed to add external subtitle: ${it.message}")
            false
        }
    }

    /**
     * Adds [path] (a retimed copy of a subtitle) as a new external track and selects it, then
     * removes [replaceTrackId], an earlier copy, so repeated retiming doesn't pile up tracks.
     * Returns the new track's id, or null when it could not be added.
     */
    fun replaceExternalSubtitle(
        path: String,
        title: String?,
        language: String?,
        replaceTrackId: Int?,
    ): Int? {
        if (path.isBlank() || !isResponsive()) return null
        return runCatching {
            val safeTitle = title?.takeIf { it.isNotBlank() }
            val safeLanguage = language?.takeIf { it.isNotBlank() }
            when {
                safeTitle != null && safeLanguage != null ->
                    mpv.command("sub-add", path, "select", safeTitle, safeLanguage)
                safeTitle != null -> mpv.command("sub-add", path, "select", safeTitle)
                else -> mpv.command("sub-add", path, "select")
            }
            mpv.setPropertyBoolean("sub-visibility", !styledSubtitlesEnabled)
            val added = mpv.getPropertyString("sid")?.toIntOrNull()
            if (replaceTrackId != null && replaceTrackId != added) removeSubtitleTrack(replaceTrackId)
            added
        }.getOrElse {
            Log.w(TAG, "Failed to replace external subtitle: ${it.message}")
            null
        }
    }

    /** Removes an external subtitle track added with [replaceExternalSubtitle]. */
    fun removeSubtitleTrack(trackId: Int): Boolean {
        if (!isResponsive()) return false
        return runCatching {
            mpv.command("sub-remove", trackId.toString())
            true
        }.getOrElse {
            Log.w(TAG, "Failed to remove subtitle track id=$trackId: ${it.message}")
            false
        }
    }

    /** The selected subtitle track id, or null when none is selected. */
    fun selectedSubtitleTrackId(): Int? {
        if (!isResponsive()) return null
        return runCatching { mpv.getPropertyString("sid")?.toIntOrNull() }.getOrNull()
    }

    fun applySubtitleLanguagePreferences(preferred: String, secondary: String?) {
        if (!initialized) return
        val languages = listOfNotNull(
            preferred.takeIf { it.isNotBlank() && !it.equals("none", ignoreCase = true) },
            secondary?.takeIf { it.isNotBlank() && !it.equals("none", ignoreCase = true) }
        )
        if (languages.isEmpty()) {
            disableSubtitles()
            return
        }
        runCatching {
            withMpv { it.setPropertyString("slang", languages.joinToString(",")) }
        }.onFailure {
            Log.w(TAG, "Failed to set subtitle language preference: ${it.message}")
        }
    }

    /**
     * Polled with playback progress, so only the selection is read each time: what each track is
     * comes from [readTrackList], read again only when the file or its track count changes (a file
     * can carry close to a hundred tracks, a dozen properties each), or for a few ticks while an
     * audio track still lacks its channel count.
     */
    fun readTrackSnapshot(mpv: MPV): MpvTrackSnapshot {
        val trackCount = runCatching { mpv.getPropertyInt("track-list/count") ?: 0 }
            .getOrDefault(0)
        if (trackCount <= 0) {
            return MpvTrackSnapshot(emptyList(), emptyList())
        }

        val path = mpv.getPropertyString("path")
        val cached = cachedTrackList?.takeIf { it.path == path && it.count == trackCount }
        val tracks = if (cached != null && !cached.awaitsChannelCount()) {
            cached.tracks
        } else {
            readTrackList(mpv, trackCount).also {
                cachedTrackList = MpvTrackListCache(
                    path = path,
                    count = trackCount,
                    tracks = it,
                    channelCountRetriesLeft = cached?.let { previous -> previous.channelCountRetriesLeft - 1 }
                        ?: TRACK_CHANNEL_COUNT_RETRIES
                )
            }
        }

        val selectedAudioTrackId = mpv.getPropertyString("aid")?.toIntOrNull()
            ?: mpv.getPropertyInt("current-tracks/audio/id")
        val selectedSubtitleTrackId = mpv.getPropertyString("sid")?.toIntOrNull()
            ?: mpv.getPropertyInt("current-tracks/sub/id")

        return MpvTrackSnapshot(
            audioTracks = tracks.filter { it.type == "audio" }
                .map { it.copy(isSelected = it.id == selectedAudioTrackId) },
            subtitleTracks = tracks.filter { it.type == "sub" }
                .map { it.copy(isSelected = it.id == selectedSubtitleTrackId) }
        )
    }

    /** The audio and subtitle tracks of the loaded file, without their selection. */
    private fun readTrackList(mpv: MPV, trackCount: Int): List<MpvTrack> {
        val tracks = mutableListOf<MpvTrack>()
        for (i in 0 until trackCount) {
            val type = mpv.getPropertyString("track-list/$i/type")?.lowercase() ?: continue
            if (type != "audio" && type != "sub") continue
            val id = mpv.getPropertyInt("track-list/$i/id") ?: continue
            val language = mpv.getPropertyString("track-list/$i/lang")
                ?.trim()
                ?.takeIf { it.isNotBlank() }
            val title = mpv.getPropertyString("track-list/$i/title")
                ?.trim()
                ?.takeIf { it.isNotBlank() }
            val codec = mpv.getPropertyString("track-list/$i/codec")
                ?.trim()
                ?.takeIf { it.isNotBlank() }
            val external = mpv.getPropertyBoolean("track-list/$i/external") == true

            tracks += if (type == "audio") {
                MpvTrack(
                    id = id,
                    type = type,
                    name = title ?: language ?: context.getString(com.nuvio.tv.R.string.player_track_audio_fallback, id),
                    language = language,
                    codec = codec,
                    channelCount = mpv.getPropertyInt("track-list/$i/demux-channel-count")
                        ?: mpv.getPropertyInt("track-list/$i/audio-channels")
                        ?: mpv.getPropertyInt("track-list/$i/channels"),
                    isSelected = false,
                    isForced = false,
                    isExternal = external
                )
            } else {
                val forced = (mpv.getPropertyBoolean("track-list/$i/forced") == true) ||
                    listOfNotNull(title, language).any { it.contains("forced", ignoreCase = true) }
                MpvTrack(
                    id = id,
                    type = type,
                    name = title ?: language ?: context.getString(com.nuvio.tv.R.string.player_track_subtitle_fallback, id),
                    language = language,
                    codec = codec,
                    channelCount = null,
                    isSelected = false,
                    isForced = forced,
                    isExternal = external
                )
            }
        }
        return tracks
    }

    /** The tracks for a caller that can't wait: none while mpv's core gives no answer. */
    fun readTrackSnapshotNow(): MpvTrackSnapshot =
        if (isResponsive()) readTrackSnapshot(mpv) else MpvTrackSnapshot(emptyList(), emptyList())

    fun readChapters(mpv: MPV): List<PlayerChapter> {
        val count = runCatching { mpv.getPropertyInt("chapter-list/count") ?: 0 }.getOrDefault(0)
        if (count <= 0) return emptyList()
        return (0 until count).mapNotNull { i ->
            val seconds = mpv.getPropertyDouble("chapter-list/$i/time") ?: return@mapNotNull null
            PlayerChapter(
                startMs = (seconds * 1000.0).roundToLong(),
                title = mpv.getPropertyString("chapter-list/$i/title")?.trim()?.takeIf { it.isNotBlank() }
            )
        }
    }

    fun releasePlayer() {
        if (!initialized) return
        mpv.removeObserver(failureObserver)
        mpv.removeObserver(observed)
        playbackFailure.set(null)
        removeCallbacks(aspectReapplyRunnable)
        // Set first: anything still queued for this instance is skipped.
        initialized = false
        runCatching { destroy() }
            .onFailure { Log.w(TAG, "Failed to destroy libmpv view cleanly: ${it.message}") }
        vpnProxy = null
        originalHttpProxy = null
        hasQueuedInitialMedia = false
        lastMediaRequestKey = null
        pendingInitialMediaUrl = null
        pendingInitialStartOption = null
        deferredLoadUntilSurface = false
        requestedMediaUrl = null
        pathAtMediaRequest = null
        appliedHi10pGnextSoftwareFallback = null
        cachedTrackList = null
        appliedAssOverride = null
        appliedStyleIsAss = null
        appliedAssBold = null
        appliedSubPos = null
        appliedSubMarginY = null
    }

    override fun initOptions() {
        mpv.command("apply-profile", "fast")
        mpv.setOptionString("msg-level", "ffmpeg=warn,vd=warn,ad=warn,vo=warn,ao=warn,demux=warn,lavf=warn,cplayer=warn,autoconvert=warn,hwupload=warn")
        setVo(if (hi10pGnextSoftwareFallbackActive) MPV_VIDEO_OUTPUT_GPU_NEXT else MPV_VIDEO_OUTPUT_GPU)
        mpv.setOptionString("gpu-context", "android")
        mpv.setOptionString("opengl-es", "yes")
        mpv.setOptionString("user-agent", PlayerMediaSourceFactory.DEFAULT_USER_AGENT)
        // Preserve native ASS/SSA styling behavior on MPV.
        mpv.setOptionString("sub-ass-override", "no")
        mpv.setOptionString("sub-codepage", "auto:utf-8")
        mpv.setOptionString("sub-font", "Roboto")
        mpv.setOptionString("sub-use-margins", "yes")
        mpv.setOptionString("sub-ass-force-margins", "yes")
        mpv.setOptionString(
            "hwdec",
            if (hi10pGnextSoftwareFallbackActive) MPV_HWDEC_DISABLED else hardwareDecodeMode.toMpvHwdecValue()
        )
        appliedHi10pGnextSoftwareFallback = hi10pGnextSoftwareFallbackActive
        mpv.setOptionString("hwdec-codecs", "h264,hevc,mpeg4,mpeg2video,vp8,vp9,av1")
        mpvVideoDecoderOptions(androidDecoderNames)?.let { mpv.setOptionString("vd-lavc-o", it) }
        mpv.setOptionString("ao", "audiotrack,opensles")
        mpv.setOptionString("audio-set-media-role", "yes")
        mpv.setOptionString("tls-verify", "yes")
        mpv.setOptionString("tls-ca-file", "${context.filesDir.path}/cacert.pem")
        mpv.setOptionString("input-default-bindings", "yes")
        mpv.setOptionString(
            "demuxer-max-bytes",
            "${mpvForwardCacheBytes(NuvioExoPlayerPerformanceHelper.getDevicePhysicalRamBytes(context))}"
        )
        // Already mpv's default, so nothing changes for other streams: stated because Usenet
        // payloads must stay in memory whatever a later default or configuration says.
        mpv.setOptionString("cache-on-disk", "no")
        mpv.setOptionString("demuxer-max-back-bytes", "${64 * 1024 * 1024}")
        mpv.setOptionString("keep-open", "yes")
        mpv.setOptionString("softvol", "yes")
        mpv.setOptionString("volume-max", MPV_MAX_VOLUME_PERCENT.toInt().toString())
    }

    override fun postInitOptions() {
        mpv.setOptionString("save-position-on-quit", "no")
    }

    override fun observeProperties() {
        // PlayerRuntimeController polls progress from [observed]. "path" stays last: mpv reports
        // changes in this order, so a new path never shows up next to the previous file's position.
        for (name in OBSERVED_FLAGS) mpv.observeProperty(name, MPV.mpvFormat.MPV_FORMAT_FLAG)
        for (name in OBSERVED_NUMBERS) mpv.observeProperty(name, MPV.mpvFormat.MPV_FORMAT_DOUBLE)
        for (name in OBSERVED_TEXTS) mpv.observeProperty(name, MPV.mpvFormat.MPV_FORMAT_STRING)
        // Track-list changes are pushed so the poll can skip re-reading an unchanged track list.
        mpv.observeProperty(MPV_TRACK_LIST_PROPERTY, MPV.mpvFormat.MPV_FORMAT_NONE)
        mpv.observeProperty(MPV_SID_PROPERTY, MPV.mpvFormat.MPV_FORMAT_STRING)
        mpv.observeProperty(MPV_SUB_TEXT_PROPERTY, MPV.mpvFormat.MPV_FORMAT_STRING)
    }

    private fun applyHeaders(headers: Map<String, String>) {
        if (headers.isEmpty()) {
            mpv.setPropertyString("http-header-fields", "")
            return
        }
        val raw = headers.entries
            .filter { it.key.isNotBlank() && it.value.isNotBlank() }
            .sortedWith(compareBy({ it.key.lowercase(Locale.ROOT) }, { it.value }))
            .joinToString(separator = ",") { (key, value) ->
                val escapedHeader = "$key: $value"
                    .replace("\\", "\\\\")
                    .replace(",", "\\,")
                escapedHeader
            }
        mpv.setPropertyString("http-header-fields", raw)
    }

    private fun buildMediaRequestKey(url: String, headers: Map<String, String>): String {
        val normalizedHeaders = headers.entries
            .filter { it.key.isNotBlank() && it.value.isNotBlank() }
            .sortedWith(compareBy({ it.key.lowercase(Locale.ROOT) }, { it.value }))
            .joinToString(separator = "|") { "${it.key.trim()}:${it.value.trim()}" }
        return "$url#$normalizedHeaders"
    }

    private fun MpvHardwareDecodeMode.toMpvHwdecValue(): String {
        return when (this) {
            MpvHardwareDecodeMode.LEGACY_DIRECT_COPY -> "mediacodec,mediacodec-copy"
            MpvHardwareDecodeMode.AUTO_SAFE -> "auto-safe"
            MpvHardwareDecodeMode.HARDWARE_COPY -> "mediacodec-copy"
            MpvHardwareDecodeMode.HARDWARE_DIRECT -> "mediacodec"
            MpvHardwareDecodeMode.DISABLED -> "no"
        }
    }

    private fun toMpvColor(color: Int): String {
        return String.format(Locale.US, "#%08X", color)
    }

    private fun applyCoverAspectScale() {
        val viewAspect = if (width > 0 && height > 0) {
            width.toFloat() / height.toFloat()
        } else {
            0f
        }
        val videoAspect = readVideoAspectRatio()

        if (videoAspect != null && videoAspect > 0f && viewAspect > 0f) {
            if (videoAspect > viewAspect) {
                scaleX = 1.0f
                scaleY = videoAspect / viewAspect
            } else {
                scaleX = viewAspect / videoAspect
                scaleY = 1.0f
            }
            return
        }

        // Fallback to a visible zoom when video metadata/aspect is unavailable.
        scaleX = MPV_COVER_FALLBACK_SCALE
        scaleY = MPV_COVER_FALLBACK_SCALE
    }

    private fun readVideoAspectRatio(): Float? {
        if (!isResponsive()) return null

        val directAspect = runCatching {
            mpv.getPropertyDouble("video-out-params/aspect")
                ?: mpv.getPropertyDouble("video-params/aspect")
        }.getOrNull()
        if (directAspect != null && directAspect > 0.0) {
            return directAspect.toFloat()
        }

        val width = runCatching {
            mpv.getPropertyInt("video-out-params/dw")
                ?: mpv.getPropertyInt("video-params/w")
        }.getOrNull() ?: return null
        val height = runCatching {
            mpv.getPropertyInt("video-out-params/dh")
                ?: mpv.getPropertyInt("video-params/h")
        }.getOrNull() ?: return null
        if (width <= 0 || height <= 0) return null

        return width.toFloat() / height.toFloat()
    }

    companion object {
        private const val TAG = "NuvioMpvSurfaceView"
        private const val MPV_TIME_POS_PROPERTY = "time-pos/full"
        private val OBSERVED_FLAGS = listOf(
            "pause", "paused-for-cache", "core-idle", "eof-reached", "seeking", "seekable", "idle-active"
        )
        private val OBSERVED_NUMBERS = listOf(
            MPV_TIME_POS_PROPERTY, "audio-pts", "audio-delay", "duration/full", "demuxer-cache-duration"
        )
        private val OBSERVED_TEXTS = listOf("vid", "video-params/gamma", "path")
        private const val MPV_SUBTITLE_REFERENCE_HEIGHT = 720f
        private const val MPV_SUBTITLE_DEFAULT_MARGIN_X = 25
        private const val MPV_SUBTITLE_INNER_PADDING_RATIO = 0.125f
        private const val MPV_VIDEO_OUTPUT_GPU = "gpu"
        private const val MPV_VIDEO_OUTPUT_GPU_NEXT = "gpu-next"
        private const val MPV_HWDEC_DISABLED = "no"
        /** `loadfile` insertion index; only meaningful for insert-at flags, -1 is mpv's default. */
        private const val LOADFILE_DEFAULT_INDEX = "-1"
        private const val MPV_COVER_FALLBACK_SCALE = 1.15f
        private const val MPV_MAX_VOLUME_PERCENT = 400.0
        private const val ASPECT_RETRY_DELAY_MS = 120L
        private const val MAX_ASPECT_RETRY_COUNT = 10
        /** Track list re-reads (one per tick) while an audio track has no channel count yet. */
        private const val TRACK_CHANNEL_COUNT_RETRIES = 10
        private const val SUBTITLE_VERTICAL_OFFSET_MIN = -20
        private const val SUBTITLE_VERTICAL_OFFSET_MAX = 50
        private const val MPV_SUB_POS_AT_BOTTOM = 103.4
        private const val MPV_SUB_POS_AT_TOP = 72.4
        private const val MPV_SUB_MARGIN_Y_MIN = 0
        private const val MPV_SUB_MARGIN_Y_MAX = 60
    }
}

private class MpvTrackListCache(
    val path: String?,
    val count: Int,
    val tracks: List<MpvTrack>,
    val channelCountRetriesLeft: Int
) {
    fun awaitsChannelCount(): Boolean =
        channelCountRetriesLeft > 0 && tracks.any { it.type == "audio" && it.channelCount == null }
}

data class MpvTrackSnapshot(
    val audioTracks: List<MpvTrack>,
    val subtitleTracks: List<MpvTrack>
)

data class MpvTrack(
    val id: Int,
    val type: String,
    val name: String,
    val language: String?,
    val codec: String?,
    val channelCount: Int?,
    val isSelected: Boolean,
    val isForced: Boolean,
    val isExternal: Boolean
)

/**
 * The path that position readings for [url] must move off. Null means none: nothing was loaded,
 * or [url] repeats a request whose media has already loaded. A repeat of a pending request keeps
 * its baseline.
 */
internal fun mpvPathBaselineForRequest(
    url: String,
    requestedUrl: String?,
    pathAtRequest: String?,
    currentPath: String?
): String? {
    if (url != requestedUrl) return currentPath?.takeIf { it.isNotEmpty() }
    return if (isMpvPositionFromMediaRequest(url, pathAtRequest, currentPath)) null else pathAtRequest
}

/**
 * mpv can keep reporting the previous file's properties until a `loadfile replace` starts the new one.
 * Readings count once `path` equals the requested URL, or differs from the path seen at request
 * time, since a URL that mpv loads as a playlist reports its entry as `path`.
 */
internal fun isMpvPositionFromMediaRequest(
    requestedUrl: String?,
    pathAtRequest: String?,
    currentPath: String?
): Boolean {
    if (requestedUrl == null) return true
    if (currentPath.isNullOrEmpty()) return false
    return currentPath == requestedUrl || currentPath != pathAtRequest
}

/** How far video may trail the audio clock outside a seek before its position is distrusted. */
internal const val MPV_VIDEO_PTS_GLITCH_MIN_SEC = 10.0

/**
 * h264_mediacodec stamps a packet that has no PTS with 0 instead of leaving it unset. On streams
 * with such packets (seen on some HLS hosts) mpv shows that frame as `time-pos` 0 while audio keeps
 * playing at the real position, so the position snaps to the start for a moment: the Skip Intro
 * button flashes mid-episode and a seek made then is counted from 0. When the video position is far
 * behind a running audio clock outside a seek, the audio clock holds the real position.
 */
internal fun mpvPlaybackPositionSec(
    timePosSec: Double,
    audioPtsSec: Double?,
    seeking: Boolean,
    audioDelaySec: Double
): Double {
    if (audioPtsSec == null || seeking) return timePosSec
    val glitchMinSec = MPV_VIDEO_PTS_GLITCH_MIN_SEC + abs(audioDelaySec)
    return if (audioPtsSec - timePosSec > glitchMinSec) audioPtsSec else timePosSec
}

/**
 * How far ahead mpv may read. 64 MB is under 9 s of a 60 Mbps 4K film, too little to ride out a
 * slow moment on Wi-Fi, so devices with plenty of memory (PC boxes) get 512 MB.
 */
internal fun mpvForwardCacheBytes(physicalRamBytes: Long): Long {
    val mb = 1024L * 1024L
    return if (physicalRamBytes >= 6L * 1024L * mb) 512L * mb else 64L * mb
}

/** The device's decoder names. They don't change while the app runs, and listing them is slow. */
private val androidDecoderNames: List<String> by lazy {
    runCatching {
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filterNot { it.isEncoder }.map { it.name }
    }.getOrDefault(emptyList())
}

/**
 * PC boxes decode with c2.ffmpeg decoders, which don't declare how big a compressed picture can be.
 * Android then allows 1 MB, and the bigger pictures of high bitrate 4K films reach the decoder in
 * pieces it can't read. Ask for 16 MB there. Other decoders declare their own size and are left alone.
 * "operating_rate" carries the size: see patchMpvDecoderInputSize in app/build.gradle.kts.
 */
internal fun mpvVideoDecoderOptions(decoderNames: List<String>): String? =
    if (decoderNames.any { it.startsWith("c2.ffmpeg.") }) "operating_rate=${16 * 1024 * 1024}" else null
