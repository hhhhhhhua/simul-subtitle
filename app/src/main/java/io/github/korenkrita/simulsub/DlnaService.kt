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
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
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
 */
class DlnaService : Service(), DlnaRenderer {
    private val main = Handler(Looper.getMainLooper())
    private var server: DlnaServer? = null
    private var player: ExoPlayer? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    /** Events the UI (player window, home card / settings) can observe; all dispatched on the main thread. */
    interface Listener {
        fun onCastState(state: DlnaTransportState, title: String?, uri: String?) {}
        fun onCastEnabled(on: Boolean, port: Int, ip: String?) {}
    }

    override fun onBind(intent: Intent?): IBinder? = null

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
                currentPlayer = this
                addListener(object : Player.Listener {
                    override fun onPlaybackStateChanged(playbackState: Int) { notifyCast() }
                    override fun onIsPlayingChanged(isPlaying: Boolean) { notifyCast() }
                    override fun onPlayerError(error: PlaybackException) {
                        log("ExoPlayer: ${error.errorCodeName} ${error.message}")
                        notifyCast()
                    }
                })
            }
    }

    /**
     * Cast media is fetched with OkHttp straight from the source: a system VPN's HTTP proxy answers 502 for LAN
     * addresses (the phone's own network, a NAS, a PC on the same Wi-Fi). ONLY LAN / loopback hosts bypass the proxy;
     * anything else follows the system default like every other request.
     */
    private fun lanDataSourceFactory(): androidx.media3.datasource.DataSource.Factory {
        val systemProxy = java.net.ProxySelector.getDefault()
        val selector = object : java.net.ProxySelector() {
            override fun select(uri: java.net.URI): List<java.net.Proxy> =
                if (DlnaNet.isLanHost(uri.host.orEmpty())) listOf(java.net.Proxy.NO_PROXY)
                else runCatching { systemProxy?.select(uri) }.getOrNull() ?: listOf(java.net.Proxy.NO_PROXY)
            override fun connectFailed(uri: java.net.URI, sa: java.net.SocketAddress, e: java.io.IOException) {
                runCatching { systemProxy?.connectFailed(uri, sa, e) }
            }
        }
        val ok = okhttp3.OkHttpClient.Builder()
            .proxySelector(selector)
            .connectTimeout(10, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(20, java.util.concurrent.TimeUnit.SECONDS)
            .build()
        val base = androidx.media3.datasource.okhttp.OkHttpDataSource.Factory(ok)
        return base
    }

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
        server?.stop(); server = null
        runCatching { player?.release() }; player = null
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
        player?.pause()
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
        val displayId = miniDisplayId
        miniActive = false
        runCatching {
            val opts = ActivityOptions.makeBasic().setLaunchDisplayId(displayId)
            startActivity(Intent(this, DlnaPlayerActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP), opts.toBundle())
        }
    }

    /** Main thread: long press on the icon toggles playback (paused -> play, playing -> pause). */
    fun togglePlayFromMini() {
        val p = player ?: return
        if (p.isPlaying) p.pause() else p.play()
        notifyCast()
    }

    private fun log(m: String) { android.util.Log.i(TAG, m) }

    // ---- DlnaRenderer (called on HTTP server threads) --------------------------------------------------------

    override fun setUri(uri: String, title: String?) {
        // a casting app often sends no DIDL title: show the file name instead of an empty card
        castTitle = title?.takeIf { it.isNotBlank() }
            ?: uri.substringAfterLast('/').substringBefore('?').substringAfterLast('#').ifBlank { "投屏内容" }
        castUri = uri
        main.post {
            val p = player ?: return@post
            videoRotation = 0
            p.setMediaItem(MediaItem.fromUri(uri))
            p.prepare()
            applyVideoRotation()
            // open the player window when a cast arrives (the user is probably looking at another app)
            miniActive = false
            startActivity(Intent(this@DlnaService, DlnaPlayerActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            notifyCast()
        }
    }

    override fun play() {
        main.post { player?.play(); notifyCast() }
    }
    override fun pause() { main.post { player?.pause(); notifyCast() } }
    override fun stop() {
        main.post {
            player?.stop(); player?.clearMediaItems()
            castTitle = null; castUri = null
            notifyCast()
        }
    }
    override fun seekTo(ms: Long) { main.post { player?.seekTo(ms.coerceAtLeast(0)); notifyCast() } }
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
            Player.STATE_READY -> if (p.isPlaying) DlnaTransportState.PLAYING else DlnaTransportState.PAUSED_PLAYBACK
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
        val open = PendingIntent.getActivity(this, 4,
            Intent(this, if (playing) DlnaPlayerActivity::class.java else MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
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

        const val ACTION_STOP = "io.github.korenkrita.simulsub.action.DLNA_STOP"
        @Volatile var running = false; private set
        @Volatile private var instance: DlnaService? = null
        /** The ExoPlayer the receiver plays with, while the service runs (for the player window). */
        @Volatile var currentPlayer: ExoPlayer? = null; private set
        @Volatile var currentState: DlnaTransportState = DlnaTransportState.NO_MEDIA_PRESENT; private set
        @Volatile var currentTitle: String? = null; private set
        @Volatile var currentUri: String? = null; private set
        @Volatile var currentEnabled = false; private set
        @Volatile var currentPort = 0; private set
        @Volatile var currentIp: String? = null; private set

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
