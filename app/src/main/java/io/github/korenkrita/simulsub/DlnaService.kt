package io.github.korenkrita.simulsub

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.net.ConnectivityManager
import android.net.Network
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.ImageButton
import android.widget.Toast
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
    private val updaters = java.util.concurrent.CopyOnWriteArrayList<Listener>()
    fun addListener(l: Listener) { updaters += l }
    fun removeListener(l: Listener) { updaters -= l }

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
        removeMini()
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
        currentState = st; currentTitle = castTitle; currentUri = castUri
        if (castTitle == null) removeMini() else updateMini()
        runCatching { getSystemService(NotificationManager::class.java).notify(2, notification()) }
        updaters.forEach { it.onCastState(st, castTitle, castUri) }
    }

    // ---- minimized: a floating icon at the left edge of the screen, tap to restore, long press pause/play -----

    private var mini: ImageButton? = null
    private var miniLp: WindowManager.LayoutParams? = null
    private var miniShown = false

    /**
     * Hides the player window and shows the floating icon (main thread). False when the overlay permission is
     * missing or the service is not running.
     */
    fun enterMini(): Boolean {
        if (server == null || !Prefs(this).dlnaOn) return false
        if (!Settings.canDrawOverlays(this)) return false
        if (miniShown) return true
        val wm = getSystemService(WindowManager::class.java) ?: return false
        val d = resources.displayMetrics
        fun dp(v: Float) = (v * d.density).toInt()
        val size = dp(48f)
        val v = ImageButton(this).apply {
            scaleType = android.widget.ImageView.ScaleType.CENTER_INSIDE
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xE626262B.toInt()); setStroke(dp(0.5f).coerceAtLeast(1), 0x33FFFFFF)
            }
            val p = dp(11f); setPadding(p, p, p, p)
            elevation = dp(4f).toFloat()
        }
        val lp = WindowManager.LayoutParams(
            size, size, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(4f)
            y = (d.heightPixels * 0.42f).toInt()
        }
        // touch: vertical drag along the edge, tap restores the window, long press pauses/plays
        val slop = ViewConfiguration.get(this).scaledTouchSlop
        var downRawY = 0f; var startY = 0f; var moved = false; var longFired = false
        val longPress = Runnable {
            if (!moved) {
                longFired = true
                val p = player ?: return@Runnable
                if (p.isPlaying) p.pause() else p.play()
                notifyCast()
                Toast.makeText(this, if (p.isPlaying) "继续播放" else "已暂停", Toast.LENGTH_SHORT).show()
            }
        }
        v.setOnTouchListener { view, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawY = e.rawY; startY = lp.y.toFloat(); moved = false; longFired = false
                    main.postDelayed(longPress, ViewConfiguration.getLongPressTimeout().toLong())
                    view.isPressed = true; true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dy = e.rawY - downRawY
                    if (!moved && kotlin.math.abs(dy) > slop) { moved = true; main.removeCallbacks(longPress) }
                    if (moved) {
                        lp.y = (startY + dy).toInt().coerceIn(0, (d.heightPixels - lp.height).coerceAtLeast(0))
                        runCatching { wm.updateViewLayout(view, lp) }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    main.removeCallbacks(longPress); view.isPressed = false
                    if (!moved && !longFired && e.actionMasked == MotionEvent.ACTION_UP) restoreFromMini()
                    true
                }
                else -> false
            }
        }
        runCatching { wm.addView(v, lp) }.onFailure { return false }
        mini = v; miniLp = lp; miniShown = true
        updateMini()
        runCatching { getSystemService(NotificationManager::class.java).notify(2, notification()) }
        return true
    }

    /** Main thread: removes the floating icon (the player window is back, or the cast is gone). */
    fun removeMini() {
        if (!miniShown) return
        miniShown = false
        val v = mini; mini = null; miniLp = null
        if (v != null) runCatching { getSystemService(WindowManager::class.java)?.removeView(v) }
        runCatching { getSystemService(NotificationManager::class.java).notify(2, notification()) }
    }

    private fun updateMini() {
        val v = mini ?: return
        val playing = currentState == DlnaTransportState.PLAYING
        v.setImageResource(if (playing) R.drawable.ic_pause else R.drawable.ic_play)
        v.contentDescription = if (playing) "正在播放，点按还原播放窗口，长按暂停" else "已暂停，点按还原播放窗口，长按继续播放"
    }

    private fun restoreFromMini() {
        removeMini()
        runCatching {
            startActivity(Intent(this, DlnaPlayerActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        }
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
            p.setMediaItem(MediaItem.fromUri(uri))
            p.prepare()
            // open the player window when a cast arrives (the user is probably looking at another app)
            removeMini()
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
            .setContentTitle(if (playing) (if (miniShown) "同传字幕：投屏播放中（已小化）" else "同传字幕：正在投屏播放") else "同传字幕：正在接收投屏")
            .setContentText(
                if (playing && miniShown) "点屏幕左侧的悬浮图标还原播放窗口（长按悬浮图标暂停 / 继续）"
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

        fun addListener(l: Listener) { instance?.addListener(l) }
        fun removeListener(l: Listener) { instance?.removeListener(l) }
        /** Main thread: hides the player window into the floating icon; false when it cannot. */
        fun enterMini(): Boolean = instance?.enterMini() ?: false
        /** Main thread: the player window is showing (or the cast ended): remove the floating icon. */
        fun clearMini() { instance?.removeMini() }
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
