package io.github.korenkrita.simulsub

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.ActivityOptions
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.hls.HlsManifest
import io.github.korenkrita.simulsub.dlna.DlnaDevice
import io.github.korenkrita.simulsub.dlna.DlnaRenderer
import io.github.korenkrita.simulsub.dlna.DlnaServer
import io.github.korenkrita.simulsub.dlna.DlnaTransportState
import io.github.korenkrita.simulsub.dlna.DlnaNet
import java.util.UUID

/**
 * The DLNA cast receiver (UPnP MediaRenderer): discovery, AVTransport / RenderingControl / ConnectionManager via
 * [DlnaServer], and playback with Media3 ExoPlayer. Started from the 投屏 setting (or [start]); the service shows a
 * notification for as long as it offers itself on the LAN, and its player window ([DlnaPlayerActivity]) opens when a
 * device starts casting to us.
 *
 * Subtitle preprocessing: the cast audio is processed (VAD + ASR + translation) into timed subtitles by [CastSubtitles]
 * under the control of a [CastSubtitlePlanner]. Playback is gated by the planner: the first [Prefs.dlnaPreSec] seconds
 * + one chunk are processed before playback starts (on a live stream, after that much has arrived), a seek to an
 * unprocessed position waits the same way, content ahead is processed up to [Prefs.dlnaAheadSec] ahead (and cached),
 * and video that is not processed is never played. A seek into already processed content plays at once without
 * reprocessing it. With [Prefs.dlnaPreprocessOn] off nothing is processed and playback is never held.
 */
@OptIn(UnstableApi::class)
class DlnaService : Service(), DlnaRenderer {
    private val main = Handler(Looper.getMainLooper())
    private var server: DlnaServer? = null
    private var player: ExoPlayer? = null
    /** The player as the player window sees it: play / pause / seek go through the subtitle gate. */
    private var gatePlayer: Player? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    // ---- subtitle preprocessing state (main thread) ----
    private var planner: CastSubtitlePlanner? = null
    private var engine: CastSubtitles? = null
    private var prefetcher: CastPrefetcher? = null
    private var source: CastSource? = null
    private var live = false
    /** live: period time (ms) of the initial live edge (end of the first playlist snapshot) */
    private var liveE0Ms = 0L
    /** live: the player's default start position is not the planner's start; seek to it once playback may start */
    private var pendingLiveStart = false
    /** the user (or the casting device) wants playback; playback may still be held by a preprocessing gate */
    private var userWantsPlay = false
    private var lastLiveEdgeSeen = -1L

    /** Events the UI (player window, home card / settings) can observe; all dispatched on the main thread. */
    interface Listener {
        fun onCastState(state: DlnaTransportState, title: String?, uri: String?) {}
        fun onCastEnabled(on: Boolean, port: Int, ip: String?) {}
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private val ticker = object : Runnable {
        override fun run() {
            if (!running) return
            tick()
            main.postDelayed(this, TICK_MS)
        }
    }

    override fun onCreate() {
        super.onCreate()
        player = ExoPlayer.Builder(this)
            .setAudioAttributes(
                AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(),
                true,
            )
            .setHandleAudioBecomingNoisy(true)
            .setMediaSourceFactory(androidx.media3.exoplayer.source.DefaultMediaSourceFactory(lanDataSourceFactory()))
            .build().apply {
                addListener(object : Player.Listener {
                    override fun onTimelineChanged(timeline: Timeline, reason: Int) {
                        ensurePlannerFromTimeline()
                        tick()
                        notifyCast()
                    }
                    override fun onPlaybackStateChanged(playbackState: Int) { tick(); notifyCast() }
                    override fun onIsPlayingChanged(isPlaying: Boolean) { notifyCast() }
                    override fun onPlayerError(error: PlaybackException) {
                        log("ExoPlayer: ${error.errorCodeName} ${error.message}")
                        recoverBehindLiveWindow(error)
                        notifyCast()
                    }
                })
            }
        gatePlayer = object : ForwardingPlayer(player!!) {
            override fun play() = requestPlay()
            override fun pause() = requestPause()
            override fun setPlayWhenReady(playWhenReady: Boolean) { if (playWhenReady) requestPlay() else requestPause() }
            override fun seekTo(positionMs: Long) = requestSeek(positionMs)
            override fun seekTo(mediaItemIndex: Int, positionMs: Long) = requestSeek(positionMs)
            override fun seekToDefaultPosition() = requestSeek(0)
            override fun seekToDefaultPosition(mediaItemIndex: Int) = requestSeek(0)
            override fun seekBack() = requestSeek(((player?.currentPosition ?: 0L) - 10_000L).coerceAtLeast(0))
            override fun seekForward() = requestSeek((player?.currentPosition ?: 0L) + 10_000L)
        }
        currentPlayer = gatePlayer
        main.postDelayed(ticker, TICK_MS)
    }

    /** A paused live cast can fall behind the sliding live window: jump back to the live edge (gated again). */
    private fun recoverBehindLiveWindow(error: PlaybackException) {
        if (!live || error.errorCode != PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) return
        val p = player ?: return
        val pl = planner ?: return
        runCatching {
            p.seekToDefaultPosition()
            p.prepare()
        }
        val tl = p.currentTimeline
        if (!tl.isEmpty()) {
            val w = tl.getWindow(0, Timeline.Window())
            val t = timelinePosMs(p.currentPosition, w)
            if (!pl.seek(t)) { p.pause(); preemptForGate(pl) }
        }
    }

    /**
     * The player reads the cast source directly with OkHttp (a system VPN's HTTP proxy answers 502 for LAN
     * addresses: [LanHttp] bypasses it for LAN hosts). The subtitle prefetcher / decoder use the shared disk cache
     * [CastMediaCache] instead; keeping the player out of it avoids SimpleCache's single-writer hole locks.
     */
    private fun lanDataSourceFactory(): androidx.media3.datasource.DataSource.Factory =
        androidx.media3.datasource.okhttp.OkHttpDataSource.Factory(LanHttp.client(20))

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            // the notification's 停止: the setting goes off with the service, so the page and the notification agree
            Prefs(this).dlnaOn = false
            stopSelf(); return START_NOT_STICKY
        }
        startForeground(2, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        val wasRunning = server != null
        if (!wasRunning) startServer()
        return START_STICKY
    }

    override fun onDestroy() {
        main.removeCallbacks(ticker)
        cancelCast()
        server?.stop(); server = null
        runCatching { player?.release() }; player = null
        gatePlayer = null
        runCatching { multicastLock?.release() }; multicastLock = null
        runCatching { networkCallback?.let { getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(it) } }
        networkCallback = null
        miniActive = false
        running = false
        instance = null
        currentPlayer = null
        currentState = DlnaTransportState.NO_MEDIA_PRESENT
        currentTitle = null; currentUri = null
        notifyEnabled()
        super.onDestroy()
    }

    // ---- DLNA server lifecycle ------------------------------------------------------------------------------

    private fun startServer() {
        val prefs = Prefs(this)
        val uuid = prefs.dlnaUuid ?: UUID.randomUUID().toString().also { prefs.dlnaUuid = it }
        // discovery needs the multicast packets to reach the socket: on Wi-Fi Android drops them without this lock
        runCatching {
            val wm = applicationContext.getSystemService(WifiManager::class.java)
            multicastLock = wm?.createMulticastLock("simulsub-dlna")?.apply { setReferenceCounted(false); acquire() }
        }
        val device = DlnaDevice(friendlyName = "同传字幕（${android.os.Build.MODEL}）", uuid = uuid)
        volumeLevel = 100; muted = false
        val s = DlnaServer(device, this, serverHeader = "SimulSub/${BuildConfig.VERSION_NAME} UPnP/1.0", log = { m, e -> log(m + (e?.let { ": $it" } ?: "")) })
        val port = try {
            s.start(prefs.dlnaPort)
        } catch (e: Exception) {
            log("DLNA: 启动失败 ${e.message}")
            runCatching { multicastLock?.release() }; multicastLock = null
            stopSelf()
            return
        }
        if (port != prefs.dlnaPort && prefs.dlnaPort != 0) prefs.dlnaPort = port
        if (prefs.dlnaPort == 0) prefs.dlnaPort = port
        server = s
        instance = this
        running = true
        getSystemService(NotificationManager::class.java).notify(2, notification())
        // network changes: the LOCATION is resolved per request, so a new Wi-Fi address needs no restart; the UI
        // just needs to redraw the shown address (and SSDP's periodic alive announcements carry the new one)
        runCatching {
            val cm = getSystemService(ConnectivityManager::class.java)
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) { main.post { notifyEnabled() } }
                override fun onLost(network: Network) { main.post { notifyEnabled() } }
                override fun onCapabilitiesChanged(network: Network, caps: android.net.NetworkCapabilities) { main.post { notifyEnabled() } }
            }
            networkCallback = cb
            cm?.registerDefaultNetworkCallback(cb)
        }
        notifyEnabled()
        main.removeCallbacks(ticker)
        main.postDelayed(ticker, TICK_MS)
    }

    private fun notifyEnabled() {
        val on = running
        val port = server?.port ?: 0
        val ip = DlnaNet.localIpv4()
        currentEnabled = on; currentPort = port; currentIp = ip
        main.post { updaters.forEach { it.onCastEnabled(on, port, ip) } }
    }

    @Volatile private var castTitle: String? = null
    @Volatile private var castUri: String? = null

    /** Main thread only (player callbacks and state posts): reads the player and tells the UI. */
    private fun notifyCast() {
        val st = stateOf(player)
        if (castTitle == null) miniActive = false
        currentState = st; currentTitle = castTitle; currentUri = castUri
        runCatching { getSystemService(NotificationManager::class.java).notify(2, notification()) }
        updaters.forEach { it.onCastState(st, castTitle, castUri) }
    }

    // ---- minimized: paused, with the app's own floating icon on the left edge of its screen ----------------
    // The icon is a view the app itself draws (MainActivity / DlnaPlayerActivity), not a system overlay: it appears
    // on the same screen as the app and needs no 悬浮窗 window. The service only remembers the state and tells the UI.

    @Volatile var miniActive = false; private set
    @Volatile var miniDisplayId = 0; private set
    /** 画面旋转（0/90/180/270，顺时针）：由播放窗口的旋转按钮设置，小化再还原保持，新投屏归零 */
    @Volatile var videoRotation = 0; private set

    /** Main thread: apply [degrees] (mod 360) to the player's video effects and remember it for the next window. */
    fun setVideoRotation(degrees: Int) {
        videoRotation = ((degrees % 360) + 360) % 360
        applyVideoRotation()
    }

    private fun applyVideoRotation() {
        val p = player ?: return
        val d = videoRotation
        val effects = if (d == 0) emptyList() else listOf(
            androidx.media3.effect.ScaleAndRotateTransformation.Builder().setRotationDegrees(d.toFloat()).build()
        )
        runCatching { p.setVideoEffects(effects) }
    }

    /** Main thread: enters the minimized state — pauses playback and tells the app's screens to show the icon. */
    fun enterMini(displayId: Int = 0): Boolean {
        if (server == null || !Prefs(this).dlnaOn) return false
        if (miniActive) return true
        requestPause()
        miniActive = true
        miniDisplayId = displayId
        notifyCast()
        return true
    }

    /** Main thread: the player window is showing again (or the cast is gone): the floating icon goes away. */
    fun clearMini() {
        if (!miniActive) return
        miniActive = false
        notifyCast()
    }

    /** Main thread: tap on the floating icon restores the full-screen player window. */
    fun restoreFromMini() {
        // back on the display the main screen is on now; the one the player was on when minimized as fallback
        val displayId = existingDisplay(Prefs(this).mainDisplayId).let { target ->
            if (target != Prefs.DISPLAY_PHONE_ID || existingDisplay(miniDisplayId) == Prefs.DISPLAY_PHONE_ID) target
            else existingDisplay(miniDisplayId)
        }
        miniActive = false
        val opts = ActivityOptions.makeBasic().setLaunchDisplayId(displayId)
        runCatching {
            startActivity(Intent(this, DlnaPlayerActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP), opts.toBundle())
        }.onFailure {
            runCatching {
                startActivity(Intent(this, DlnaPlayerActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
        }
    }

    /** Main thread: long press on the icon toggles playback (paused -> play, playing -> pause). */
    fun togglePlayFromMini() {
        if (userWantsPlay) requestPause() else requestPlay()
        notifyCast()
    }

    /**
     * Main thread: the 预处理开关 changed (settings page or player window). Persists it and applies it to the cast
     * that is running now: off stops the workers and prefetcher at once and lets playback run ungated; on starts
     * them again and gates at the current position if it has not been processed yet.
     */
    fun setPreprocessOn(on: Boolean) {
        val prefs = Prefs(this)
        if (prefs.dlnaPreprocessOn != on) prefs.dlnaPreprocessOn = on
        val pl = planner
        val src = source
        if (pl != null) {
            if (on) {
                pl.setBypass(false)
                if (src != null && engine == null) startEngine(src, pl)
            } else {
                pl.setBypass(true)
                runCatching { engine?.stop() }
                engine = null
                runCatching { prefetcher?.stop() }
                prefetcher = null
            }
        }
        tick()
        notifyCast()
    }

    private fun log(m: String) { android.util.Log.i(TAG, m) }

    // ---- playback control through the subtitle gate (main thread) --------------------------------------------

    private fun requestPlay() {
        userWantsPlay = true
        tick()
        notifyCast()
    }

    private fun requestPause() {
        userWantsPlay = false
        player?.pause()
        notifyCast()
    }

    private fun requestSeek(ms: Long) {
        val p = player ?: return
        var target = ms.coerceAtLeast(0)
        val pl = planner
        val tl = p.currentTimeline
        if (pl == null || tl.isEmpty()) { p.seekTo(target); return }
        val w = tl.getWindow(0, Timeline.Window())
        pendingLiveStart = false
        var t = timelinePosMs(target, w)
        if (live) {
            // the planner's timeline starts at the cast-start live edge: earlier content is not processed and not
            // offered; map the seek to the nearest cast-timeline position inside the live window
            val tc = t.coerceAtLeast(0)
            val wp = windowPosForT(tc, w)
            if (wp != null) { target = wp; t = tc }
        }
        val allowed = pl.seek(t)
        p.seekTo(target)
        if (!allowed) {
            // a seek to an unprocessed position: hold playback until that window is processed
            p.pause()
            preemptForGate(pl)
        }
        notifyCast()
        tick()
    }

    /** Main thread, every [TICK_MS]: keeps the planner's position current and lets playback run only on processed video. */
    private fun tick() {
        val p = player ?: return
        if (p.mediaItemCount == 0) return
        if (planner == null) { ensurePlannerFromTimeline(); if (planner == null) return }
        val pl = planner ?: return
        val tl = p.currentTimeline
        if (tl.isEmpty) return
        val w = tl.getWindow(0, Timeline.Window())
        val manifest = w.manifest
        if (live) {
            if (manifest is HlsManifest) observeLive(manifest, w)
            updateLiveEdge()
        } else if (manifest !is HlsManifest) {
            val d = p.duration
            if (d != C.TIME_UNSET && d > 0) pl.setDuration(d)
        }
        if (p.playbackState == Player.STATE_IDLE || p.playbackState == Player.STATE_ENDED) return
        val t = timelinePosMs(p.currentPosition, w)
        if (!userWantsPlay) {
            if (p.playWhenReady) p.pause()
            return
        }
        if (live && pendingLiveStart) {
            // start at the planner's position (the cast-start live edge), not at the player's default live offset;
            // the planner's gate holds playback until that window is processed
            val t0 = pl.position()
            if (!pl.playAllowed(t0)) {
                if (p.playWhenReady) p.pause()
                return
            }
            val wp = windowPosForT(t0, w)
            if (wp == null) {
                // the planner's position has slid out of the live window: continue at the oldest available content,
                // which has to be processed like any unprocessed position
                val oldest = timelinePosMs(0, w)
                pendingLiveStart = false
                val ok = pl.seek(oldest)
                p.seekTo(0)
                if (!ok) { p.pause(); preemptForGate(pl) }
                return
            }
            pendingLiveStart = false
            p.seekTo(wp)
            return
        }
        pl.onPosition(t)
        if (!pl.playAllowed(t)) {
            // the gate is open (or the position is not processed): hold the player here
            if (p.playWhenReady) p.pause()
            if (!pl.gateOpen()) {
                pl.openGate(t, partial = live)
                preemptForGate(pl)
            }
            return
        }
        // pause just before the processed range ends, so unprocessed video is never shown (strict on live too)
        val rem = pl.remainingCoveredMs(t)
        val ahead = t + PAUSE_MARGIN_MS + 100
        if (rem in 1 until PAUSE_MARGIN_MS && !pl.isProcessed(ahead) && !pl.endsAtOrBefore(ahead)) {
            if (p.playWhenReady) p.pause()
            if (!pl.gateOpen()) {
                pl.openGate(t, partial = live)
                preemptForGate(pl)
            }
            return
        }
        if (!p.playWhenReady) {
            p.play()
            notifyCast()
        }
    }

    /**
     * The worker is taken off an ahead range so it can process the gate's window now. When the range in flight already
     * covers that window's unprocessed part, it is left alone: preempting would throw the work away and repeat it.
     */
    private fun preemptForGate(pl: CastSubtitlePlanner) {
        if (pl.inFlightCoversGate()) return
        engine?.preempt()
    }

    private fun timelinePosMs(windowPosMs: Long, w: Timeline.Window): Long {
        if (!live) return windowPosMs
        val shiftMs = w.positionInFirstPeriodUs / 1000
        return windowPosMs + shiftMs - liveE0Ms
    }

    /** The player's window position for cast-timeline time [t]; null when it is outside the live window. */
    private fun windowPosForT(t: Long, w: Timeline.Window): Long? {
        if (!live) return t
        val shiftMs = w.positionInFirstPeriodUs / 1000
        val wp = t + liveE0Ms - shiftMs
        val dur = if (w.durationUs == C.TIME_UNSET || w.durationUs < 0) Long.MAX_VALUE else w.durationUs / 1000
        return if (wp in 0..dur) wp else null
    }

    private fun observeLive(manifest: HlsManifest, w: Timeline.Window) {
        val src = source as? CastLiveHlsSource ?: return
        val shiftMs = w.positionInFirstPeriodUs / 1000
        src.observe(manifest.mediaPlaylist, shiftMs - liveE0Ms)
    }

    private fun updateLiveEdge() {
        val src = source as? CastLiveHlsSource ?: return
        val pl = planner ?: return
        val e = src.edgeMs()
        if (e != lastLiveEdgeSeen) { lastLiveEdgeSeen = e; pl.updateLiveEdge(e) }
    }

    /** Main thread: once the player has a timeline, build the subtitle source and planner for it. */
    private fun ensurePlannerFromTimeline() {
        val p = player ?: return
        val tl = p.currentTimeline
        if (tl.isEmpty) return
        val w = tl.getWindow(0, Timeline.Window())
        val manifest = w.manifest
        // the URL looked progressive but the media is an HLS playlist: rebuild for HLS (the early progressive
        // planner/engine could not decode it)
        if (manifest is HlsManifest && (source is CastProgressiveSource || source == null)) {
            if (source is CastProgressiveSource) {
                engine?.stop(); engine = null
                planner = null; source = null
                currentPlanner = null
            }
        } else if (planner != null) return
        val prefsNow = Prefs(this)
        val pre = prefsNow.dlnaPreSec * 1000L
        val par = prefsNow.dlnaParallel
        val ahead = prefsNow.dlnaAheadSec * 1000L
        if (manifest is HlsManifest) {
            val playlist = manifest.mediaPlaylist
            if (w.isLive) {
                live = true
                val shiftMs = w.positionInFirstPeriodUs / 1000
                liveE0Ms = shiftMs + playlist.durationUs / 1000
                val planner = CastSubtitlePlanner(pre, aheadMs = ahead, live = true, maxParallel = par)
                planner.setBypass(!prefsNow.dlnaPreprocessOn)
                planner.setLiveWindow(liveE0Ms)
                val src = CastLiveHlsSource()
                source = src
                this.planner = planner
                publishPlanner(planner, live = true, e0Ms = liveE0Ms)
                src.observe(playlist, shiftMs - liveE0Ms)
                updateLiveEdge()
                pendingLiveStart = true
                startEngine(src, planner)
            } else {
                val segs = hlsSegments(playlist, w.positionInFirstPeriodUs)
                val src = CastVodHlsSource(segs)
                source = src
                val duration = when {
                    w.durationUs != C.TIME_UNSET && w.durationUs > 0 -> w.durationUs / 1000
                    playlist.durationUs > 0 -> playlist.durationUs / 1000
                    else -> -1L
                }
                val planner = CastSubtitlePlanner(pre, aheadMs = ahead, live = false, durationMs = duration, maxParallel = par)
                planner.setBypass(!prefsNow.dlnaPreprocessOn)
                // an EXT-X-START offset: the player starts there by default, so preprocessing starts there too
                val startMs = if (w.defaultPositionUs > 0) w.defaultPositionUs / 1000 else 0L
                if (startMs > 0) planner.seek(startMs)
                this.planner = planner
                publishPlanner(planner, live = false, e0Ms = 0)
                startEngine(src, planner)
            }
        } else {
            val uri = castUri ?: return
            val src = CastProgressiveSource(uri)
            source = src
            val d = p.duration
            val duration = if (d != C.TIME_UNSET && d > 0) d else -1L
            val planner = CastSubtitlePlanner(pre, aheadMs = ahead, live = false, durationMs = duration, maxParallel = par)
            planner.setBypass(!prefsNow.dlnaPreprocessOn)
            this.planner = planner
            publishPlanner(planner, live = false, e0Ms = 0)
            startEngine(src, planner)
        }
    }

    private fun publishPlanner(pl: CastSubtitlePlanner, live: Boolean, e0Ms: Long) {
        currentPlanner = pl
        currentLive = live
        currentLiveE0Ms = e0Ms
    }

    private fun startEngine(src: CastSource, pl: CastSubtitlePlanner) {
        engine?.stop()
        prefetcher?.stop()
        engine = null
        prefetcher = null
        val on = Prefs(this).dlnaPreprocessOn
        pl.setBypass(!on)
        if (!on) return // preprocessing switched off: nothing is processed or prefetched, nothing is gated
        // keeps the next dlnaAheadSec seconds of media after the playback position cached on disk for the preprocessor
        prefetcher = CastPrefetcher(this, src, pl, log = { log(it) }).also { it.start() }
        val e = CastSubtitles(this, src, pl, Prefs(this), onChanged = {
            tick()
            notifyCast()
        }, log = { log(it) })
        engine = e
        e.start()
    }

    /** Stops preprocessing and drops the planner (new cast, stop, destroy). Main thread. */
    private fun cancelCast() {
        runCatching { engine?.stop() }
        engine = null
        runCatching { prefetcher?.stop() }
        prefetcher = null
        planner = null
        source = null
        live = false
        liveE0Ms = 0L
        pendingLiveStart = false
        lastLiveEdgeSeen = -1L
        userWantsPlay = false
        currentPlanner = null
        currentLive = false
        currentLiveE0Ms = 0L
    }

    // ---- DlnaRenderer (called on HTTP server threads) --------------------------------------------------------

    override fun setUri(uri: String, title: String?) {
        // a casting app often sends no DIDL title: show the file name instead of an empty card
        castTitle = title?.takeIf { it.isNotBlank() }
            ?: uri.substringAfterLast('/').substringBefore('?').substringAfterLast('#').ifBlank { "投屏内容" }
        castUri = uri
        main.post {
            val p = player ?: return@post
            cancelCast()
            runCatching { p.pause() }
            userWantsPlay = false
            videoRotation = 0
            // a progressive source can be prepared for preprocessing at once; an HLS one waits for its playlist
            // (the player's first timeline), which tells VOD from live
            if (!isHlsUri(uri)) {
                val prefsNow = Prefs(this)
                val pre = prefsNow.dlnaPreSec * 1000L
                val src = CastProgressiveSource(uri)
                source = src
                val pl = CastSubtitlePlanner(pre, aheadMs = prefsNow.dlnaAheadSec * 1000L, live = false, maxParallel = prefsNow.dlnaParallel)
                pl.setBypass(!prefsNow.dlnaPreprocessOn)
                planner = pl
                publishPlanner(pl, live = false, e0Ms = 0)
                startEngine(src, pl)
            }
            p.setMediaItem(MediaItem.fromUri(uri))
            p.prepare()
            applyVideoRotation()
            // open the player window when a cast arrives (the user is probably looking at another app), on the same
            // display as the main screen
            miniActive = false
            launchPlayer(mainDisplay())
            notifyCast()
        }
    }

    /** [displayId] when that display exists now, else the phone's own screen (0). */
    private fun existingDisplay(displayId: Int): Int {
        val dm = getSystemService(android.hardware.display.DisplayManager::class.java) ?: return Prefs.DISPLAY_PHONE_ID
        return if (runCatching { dm.getDisplay(displayId) }.getOrNull() != null) displayId else Prefs.DISPLAY_PHONE_ID
    }

    /** The display the main screen is on (the DLNA player window opens there too), if it still exists. */
    private fun mainDisplay(): Int = existingDisplay(Prefs(this).mainDisplayId)

    /**
     * Opens the player window on [displayId] (the display the main screen is on). A display that no longer exists
     * is not an error: the window then opens on the default display.
     */
    private fun launchPlayer(displayId: Int) {
        val target = existingDisplay(displayId)
        val opts = ActivityOptions.makeBasic().setLaunchDisplayId(target)
        runCatching {
            startActivity(Intent(this, DlnaPlayerActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP), opts.toBundle())
        }.onFailure {
            runCatching {
                val fallback = ActivityOptions.makeBasic().setLaunchDisplayId(Prefs.DISPLAY_PHONE_ID)
                startActivity(Intent(this, DlnaPlayerActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP), fallback.toBundle())
            }.onFailure {
                runCatching { startActivity(Intent(this, DlnaPlayerActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            }
        }
    }

    private fun isHlsUri(uri: String): Boolean {
        val path = uri.substringBefore('?').substringBefore('#')
        return path.endsWith(".m3u8", ignoreCase = true) || path.endsWith(".m3u", ignoreCase = true) ||
            uri.contains(".m3u8", ignoreCase = true)
    }

    override fun play() {
        main.post { requestPlay() }
    }
    override fun pause() { main.post { requestPause() } }
    override fun stop() {
        main.post {
            cancelCast()
            player?.stop(); player?.clearMediaItems()
            castTitle = null; castUri = null
            notifyCast()
        }
    }
    override fun seekTo(ms: Long) { main.post { requestSeek(ms.coerceAtLeast(0)) } }
    override fun positionMs(): Long = onMain { player?.currentPosition ?: 0L } ?: 0L
    override fun durationMs(): Long = onMain {
        val d = player?.duration ?: 0L
        if (d == C.TIME_UNSET || d < 0) 0L else d
    } ?: 0L
    override fun transportState(): DlnaTransportState = onMain { stateOf(player) } ?: DlnaTransportState.NO_MEDIA_PRESENT
    override fun setVolume(volume: Int) {
        // RenderingControl volume is 0..100; ExoPlayer's linear volume is 0..1
        val v = volume.coerceIn(0, 100)
        main.post { volumeLevel = v; applyVolume() }
    }
    override fun volume(): Int = volumeLevel
    override fun setMute(mute: Boolean) { main.post { muted = mute; applyVolume() } }
    override fun muted(): Boolean = muted

    @Volatile private var volumeLevel = 100
    @Volatile private var muted = false
    private fun applyVolume() { player?.volume = if (muted) 0f else volumeLevel / 100f }

    private fun stateOf(p: ExoPlayer?): DlnaTransportState {
        if (p == null) return DlnaTransportState.NO_MEDIA_PRESENT
        if (p.mediaItemCount == 0) return DlnaTransportState.NO_MEDIA_PRESENT
        return when (p.playbackState) {
            Player.STATE_IDLE -> if (p.playerError != null) DlnaTransportState.STOPPED else DlnaTransportState.NO_MEDIA_PRESENT
            Player.STATE_BUFFERING -> DlnaTransportState.TRANSITIONING
            Player.STATE_READY -> when {
                p.isPlaying -> DlnaTransportState.PLAYING
                // held by the subtitle preprocessing gate: the cast is starting, not paused by the user
                userWantsPlay && planner?.gateOpen() == true -> DlnaTransportState.TRANSITIONING
                else -> DlnaTransportState.PAUSED_PLAYBACK
            }
            Player.STATE_ENDED -> DlnaTransportState.STOPPED
            else -> DlnaTransportState.NO_MEDIA_PRESENT
        }
    }

    /** Runs [f] on the main thread and waits for its result (the HTTP thread calling is not the main thread). */
    private fun <T> onMain(f: () -> T): T? {
        if (Looper.myLooper() == Looper.getMainLooper()) return f()
        val box = arrayOfNulls<Any?>(1)
        val done = java.util.concurrent.CountDownLatch(1)
        main.post { try { box[0] = f() } finally { done.countDown() } }
        return if (runCatching { done.await(2, java.util.concurrent.TimeUnit.SECONDS) }.getOrDefault(false)) {
            @Suppress("UNCHECKED_CAST") (box[0] as T)
        } else null
    }

    private fun notification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("dlna", "投屏接收", NotificationManager.IMPORTANCE_LOW))
        val stop = PendingIntent.getService(this, 3, Intent(this, DlnaService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        val playing = castTitle != null && server != null
        val openIntent = Intent(this, if (playing) DlnaPlayerActivity::class.java else MainActivity::class.java)
        if (playing) openIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val open = PendingIntent.getActivity(this, 4, openIntent, PendingIntent.FLAG_IMMUTABLE,
            if (playing) ActivityOptions.makeBasic().setLaunchDisplayId(mainDisplay()).toBundle() else null)
        val ip = DlnaNet.localIpv4()
        return Notification.Builder(this, "dlna")
            .setSmallIcon(R.drawable.ic_stat_caption)
            .setColor(getColor(R.color.brand))
            .setContentTitle(if (playing) (if (miniActive) "同传字幕：投屏已小化" else "同传字幕：正在投屏播放") else "同传字幕：正在接收投屏")
            .setContentText(
                if (playing && miniActive) "已暂停。点左侧悬浮图标还原播放窗口，长按图标继续播放"
                else if (playing) "正在播放：${castTitle}（点这里打开播放窗口）"
                else if (ip != null) "在手机或电脑的「投屏」里选择这台设备（$ip:${server?.port ?: 0}）"
                else "连接 Wi-Fi 后，在手机或电脑的「投屏」里选择这台设备"
            )
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "停止投屏接收", stop).build())
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val TAG = "jpsub-dlna"
        private const val TICK_MS = 100L
        /** pause this long before the processed range ends, so unprocessed video is never shown */
        private const val PAUSE_MARGIN_MS = 300L

        const val ACTION_STOP = "io.github.korenkrita.simulsub.action.DLNA_STOP"
        @Volatile var running = false; private set
        @Volatile private var instance: DlnaService? = null
        /** The player the receiver plays with, while the service runs (for the player window); play/pause/seek go through the gate. */
        @Volatile var currentPlayer: Player? = null; private set
        /** The subtitle planner of the cast being played (the player window reads the subtitles from it). */
        @Volatile var currentPlanner: CastSubtitlePlanner? = null; private set
        @Volatile var currentLive = false; private set
        @Volatile var currentLiveE0Ms = 0L; private set
        @Volatile var currentState: DlnaTransportState = DlnaTransportState.NO_MEDIA_PRESENT; private set
        @Volatile var currentTitle: String? = null; private set
        @Volatile var currentUri: String? = null; private set
        @Volatile var currentEnabled = false; private set
        @Volatile var currentPort = 0; private set
        @Volatile var currentIp: String? = null; private set

        /** The player window's window position [windowPosMs] on the cast timeline (live: the planner's timeline). */
        fun timelinePosMs(p: Player?, windowPosMs: Long): Long {
            if (!currentLive) return windowPosMs
            val tl = p?.currentTimeline ?: return windowPosMs
            if (tl.isEmpty) return windowPosMs
            val w = tl.getWindow(0, Timeline.Window())
            return windowPosMs + w.positionInFirstPeriodUs / 1000 - currentLiveE0Ms
        }

        /** The subtitle lines on screen now (at most [maxLines], oldest first). */
        fun subtitleLines(maxLines: Int): List<CastCue> {
            val pl = currentPlanner ?: return emptyList()
            val p = currentPlayer ?: return emptyList()
            if (p.mediaItemCount == 0) return emptyList()
            return pl.visibleCues(timelinePosMs(p, p.currentPosition), maxLines)
        }

        /** What the player window shows while preprocessing holds playback; null when not waiting. */
        fun preprocessMessage(): String? {
            val pl = currentPlanner ?: return null
            if (!pl.gateOpen()) return null
            if (currentLive) {
                val g = pl.gateStart() ?: return null
                val need = g + pl.windowMs()
                if (pl.liveEdge() < need) return "正在等待直播内容，准备字幕…"
            }
            return "正在预处理字幕…"
        }

        /** The listener list lives with the class, not the running service: a page may register before the service
         *  starts (or after it died) and still hears the next change. Main thread. */
        private val updaters = java.util.concurrent.CopyOnWriteArrayList<Listener>()
        fun addListener(l: Listener) { updaters += l }
        fun removeListener(l: Listener) { updaters -= l }
        /** Main thread: hides the player window into the floating icon; false when it cannot. */
        fun enterMini(displayId: Int = 0): Boolean = instance?.enterMini(displayId) ?: false
        /** Main thread: the player window is showing (or the cast ended): the floating icon goes away. */
        fun clearMini() { instance?.clearMini() }
        fun restoreFromMini() { instance?.restoreFromMini() }
        fun togglePlayFromMini() { instance?.togglePlayFromMini() }
        /** Main thread: applies the 预处理开关 now (and persists it in [Prefs.dlnaPreprocessOn]). */
        fun setPreprocessOn(on: Boolean) { instance?.setPreprocessOn(on) }
        fun isMini(): Boolean = instance?.miniActive ?: false
        fun miniDisplay(): Int = instance?.miniDisplayId ?: 0
        /** 当前画面旋转角度（顺时针，0/90/180/270）；播放窗口还原时沿用 */
        val rotation: Int get() = instance?.videoRotation ?: 0
        fun rotateVideo(degrees: Int) { instance?.setVideoRotation(degrees) }
        /** Turns the receiver on or off to match the saved setting (called on the main thread). */
        fun sync(ctx: Context) {
            if (Prefs(ctx).dlnaOn) start(ctx) else stop(ctx)
        }

        /** Starts the receiver (idempotent). The setting's switch calls this when it is turned on. */
        fun start(ctx: Context) {
            runCatching { ctx.startForegroundService(Intent(ctx, DlnaService::class.java)) }
        }
        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, DlnaService::class.java))
        }
    }
}
