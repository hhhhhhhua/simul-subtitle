package io.github.korenkrita.simulsub

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.util.Log
import android.util.TypedValue
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.TextView
import java.io.File

/**
 * Foreground service: playback capture → [CaptionSession] (Silero VAD → [Segmenter] → [Pipeline]) → overlay.
 * Everything heavy happens on its own threads; the main thread only renders the overlay.
 */
class CaptionService : Service(), SessionHost {
    private val main = Handler(Looper.getMainLooper())
    /** The app whose sound the session hears (uid), chosen in the picker; -1 = none (not started). */
    @Volatile private var targetUid = -1
    private var overlay: CaptionOverlayView? = null
    override val prefs by lazy { Prefs(this) }
    private val session by lazy { CaptionSession(this) }
    /**
     * The screen came on: a pause's timer does not count deep sleep, so a pause that ended while the phone slept
     * is shown as over now.
     */
    private val screenOn = object : android.content.BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) { session.refresh() }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) { stopSelf(); return START_NOT_STICKY }
        // the home screen's and the notification's 暂停/继续; a service started only for it has nothing to pause
        if (intent?.action == ACTION_PAUSE) { if (running) togglePause() else stopSelf(); return START_NOT_STICKY }
        if (running) return START_NOT_STICKY
        val uid = intent?.getIntExtra(EXTRA_UID, -1) ?: -1
        if (uid < 0) { stopSelf(); return START_NOT_STICKY }
        targetUid = uid
        startForeground(1, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        registerReceiver(screenOn, android.content.IntentFilter(Intent.ACTION_SCREEN_ON))
        // a screen plugged in or pulled out: the captions follow (自动 switches screens, 外接屏 waits for one)
        listenScreens = true
        getSystemService(DisplayManager::class.java)?.registerDisplayListener(displayListener, main)
        running = true
        // the display list with the apps on each (for 自动: OneStep's display) comes from the privileged side and
        // may start `su` / wait on Shizuku: read it off the main thread, then place the overlay
        overlayThread = Thread({
            runCatching { PrivCaptureClient.screens(this) }
            main.post { if (running && !overlayReady) { overlayReady = true; showOverlay() } }
        }, "caption-display").also { it.start() }
        session.start()
        return START_NOT_STICKY
    }

    override fun post(r: () -> Unit) { main.post(r) }
    override fun postDelayed(r: () -> Unit, ms: Long): AutoCloseable {
        val run = Runnable(r)
        main.postDelayed(run, ms)
        return AutoCloseable { main.removeCallbacks(run) }
    }
    // counts deep sleep: a 429's pause ends on time while the phone sleeps
    override fun clock() = android.os.SystemClock.elapsedRealtime()
    override fun logInfo(m: String) { Log.i(TAG, m) }
    override fun logWarn(m: String, e: Throwable?) { Log.w(TAG, m, e) }
    override val logRoot: File get() = getExternalFilesDir(null)!!
    override val appVersion: String get() = BuildConfig.VERSION_NAME
    override fun deviceInfo(byokUrl: String?): Map<String, Any?> =
        mapOf("device" to "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}")
    override val deviceWord = "手机"
    override val endHint = "点字幕再点 ✕ 结束"

    override fun loadModels(asrThreads: Int, asrId: String): SpeechModels {
        // downloaded models (asr/[id]) live in the app's files, next to the bundled ones in its assets
        SherpaModels.filesRoot = filesDir
        val vad = SileroProb(assets)
        val m = runCatching { SherpaModels(assets, asrThreads) }.getOrElse { vad.release(); throw it }
        return object : SpeechModels {
            override fun asr(id: String) = m.asr(id)
            override fun vadProb(frame: FloatArray) = vad.prob(frame)
            override fun release() { m.release(); vad.release() }
        }
    }

    /**
     * The session's audio: the chosen app's playback, recorded by root / Shizuku ([PrivCaptureClient]). No
     * MediaProjection consent dialog and no RECORD_AUDIO; the policy mix matches that app's uid only.
     */
    override fun openAudio(log: SessionLog?): AudioSource {
        val uid = targetUid
        check(uid >= 0) { "没有选择要听哪个 App 的声音，请回到首页重新开始" }
        log?.write(mapOf("ev" to "priv_mode", "mode" to PrivCaptureClient.currentMode.name.lowercase(), "uid" to uid))
        return PrivCaptureClient.open(this, uid)
    }

    override fun show(lines: List<CaptionLine>, diag: String?, mtLight: ServiceStatus.Light, jevLight: ServiceStatus.Light,
                      mtReason: String?, jevReason: String?) {
        // the last update, so a window that moves to another screen shows the captions at once instead of "正在听…"
        lastShown = Shown(lines, diag, mtLight, jevLight, mtReason, jevReason)
        val v = overlay ?: return
        v.setLines(lines.map { CaptionOverlayView.Line(it.zh, it.ja, it.isFinal, it.id) }, diag)
        relayoutCaptions()
        v.setServices(mtLight, jevLight, mtReason, jevReason)
    }
    private class Shown(val lines: List<CaptionLine>, val diag: String?, val mt: ServiceStatus.Light,
                        val jev: ServiceStatus.Light, val mtReason: String?, val jevReason: String?)
    private var lastShown: Shown? = null
    // the captions and the message stay on the overlay until the user ends them (✕ or the notification)
    override fun ended() {
        main.post {
            if (!running) return@post // stopped meanwhile: no notification to bring back
            // nothing runs to pause any more: the pause buttons go, the stop ones stay
            ended = true; paused = false
            overlay?.setPaused(false); overlay?.setPauseShown(false)
            getSystemService(NotificationManager::class.java).notify(1, notification())
        }
    }
    override fun finished() { stopSelf() }

    private var overlayReady = false
    private var overlayThread: Thread? = null

    private fun showOverlay() {
        if (!overlayReady) return
        val d = targetDisplay()
        val ctx: Context = if (d == null) this else createDisplayContext(d)
        val v = CaptionOverlayView(ctx, interactive = true)
        v.setColors(CaptionOverlayView.palette(prefs.palette))
        v.applyStyle(prefs.textSp.coerceIn(CaptionOverlayView.MIN_SP, CaptionOverlayView.MAX_SP), prefs.bgAlpha)
        buildOverlay(ctx, v, if (d == null) Prefs.DISPLAY_PHONE_ID else d.displayId)
        overlay = v
        shownOn = if (d == null) Prefs.DISPLAY_PHONE_ID else d.displayId
        // the captions the session last showed, so the new window is not blank until the next sentence
        lastShown?.let { s ->
            v.setLines(s.lines.map { CaptionOverlayView.Line(it.zh, it.ja, it.isFinal, it.id) }, s.diag)
            v.setServices(s.mt, s.jev, s.mtReason, s.jevReason)
            v.setPaused(paused); v.setPauseShown(!ended)
        }
    }

    /**
     * The screen the captions go on, from [Prefs.captionDisplay]. Null: the phone's own screen.
     *
     * 自动 picks the display the OneStep (ColorOS 跨屏 / 传送门) main screen is on — the virtual OneStepSlot display
     * that carries com.sangluo.onestepc16/…MainActivity — so subtitles follow the app the user is watching there.
     * The virtual / cast displays are not in the presentation category, so the privileged side (Shizuku / root)
     * reports every display and the visible tasks on each; without it, the old rule (the biggest connected
     * presentation screen, else the phone) still applies. A particular screen that is gone falls back to the phone.
     */
    private fun targetDisplay(): Display? {
        val mode = prefs.captionDisplay
        if (mode == Prefs.DISPLAY_PHONE) return null
        val dm = getSystemService(DisplayManager::class.java) ?: return null
        val phone = Display.DEFAULT_DISPLAY
        // the screens the captions may use: every valid display except the phone (internal, HDMI, USB-C, OneStep)
        // never blocks the main thread (no Shizuku / su here): the local display list plus the last privileged app
        // map; when that map is missing, OneStep's OneStepSlot screens are still recognised by name
        val all = PrivCaptureClient.quickScreens(this)
            .filter { it.id != phone && it.width > 0 && it.height > 0 }
        val byId = all.associateBy { it.id }
        // a particular screen that is plugged out: the phone shows the captions until it is back
        val chosen = mode.toIntOrNull()?.let { id -> byId[id] }
        if (chosen != null) return dm.getDisplay(chosen.id)
        if (mode != Prefs.DISPLAY_AUTO) return null
        // 自动: the display OneStep's MainActivity runs on (the OneStep slot the user is watching); none there:
        // any connected screen (the list is ordered by display id, so the pick is deterministic)
        val pick = all.firstOrNull { it.hasOneStep } ?: all.firstOrNull()
        return pick?.let { dm.getDisplay(it.id) }
    }

    /**
     * Adds the overlay window on [ctx]'s screen ([screenId], for the saved placement). Without a connected screen that
     * is the phone's, exactly as before: the window's x/y are relative to the usable area (the frame that excludes the
     * status and navigation bars).
     */
    private fun buildOverlay(ctx: Context, v: CaptionOverlayView, screenId: Int) {
        val wm = ctx.getSystemService(WindowManager::class.java)
        val dm = ctx.resources.displayMetrics
        // usable area: current window bounds (follows rotation) minus status / navigation bars. Only its size is
        // used: the overlay's x/y are already relative to that area (its parent frame excludes the bars).
        fun area(): android.graphics.Rect {
            if (android.os.Build.VERSION.SDK_INT < 30) return android.graphics.Rect(0, 0, dm.widthPixels, dm.heightPixels)
            val m = wm.currentWindowMetrics
            val i = m.windowInsets.getInsetsIgnoringVisibility(android.view.WindowInsets.Type.systemBars() or android.view.WindowInsets.Type.displayCutout())
            return android.graphics.Rect(m.bounds.left + i.left, m.bounds.top + i.top, m.bounds.right - i.right, m.bounds.bottom - i.bottom)
        }
        // a placement made on another screen (or before any) does not apply here: start from the default place
        val placedHere = prefs.overlayDisplay == screenId
        var cardW = (area().width() * prefs.widthFrac).toInt()
        var toolbarShown = false
        val lp = WindowManager.LayoutParams(
            cardW,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (prefs.overlayX.takeIf { placedHere && it >= 0 }) ?: ((area().width() - cardW) / 2)
            y = (prefs.overlayY.takeIf { placedHere && it >= 0 }) ?: (area().height() * 2 / 3)
            // no system move animation: otherwise a card that grows upward first shows a frame grown downward and
            // then glides back for ~200 ms, and a drag lags behind the finger. Hidden API (allowed as "unsupported",
            // test-api); if a later Android refuses it, windows just animate their moves again.
            // (The unlock button gets the same below.)
            runCatching { WindowManager.LayoutParams::class.java.getField("privateFlags").let { f -> f.setInt(this, f.getInt(this) or PRIVATE_FLAG_NO_MOVE_ANIMATION) } }
        }
        // Where the user put the card (its top-left in the usable area). The window is derived from it on every
        // layout: closed, the window is exactly the card, so no invisible area blocks touches to the app underneath;
        // open, it also covers the toolbar, which is centred under the card but shifted to stay on screen (and put
        // above the card when there is no room below). The card itself never moves when the toolbar opens.
        var cardX = lp.x; var cardY = lp.y
        var shownX = cardX; var shownY = cardY // where layout() last put the card (cardX / cardY clamped to the screen)
        // ≥ 0: the card keeps this bottom edge (px in the usable area) and grows upward; -1: it keeps its top edge
        var bottomY = -1
        // Locked: the overlay window is untouchable (touches pass through to the app underneath) and this separate
        // small button in the card's bottom-right corner is the only thing that still takes touches; tapping it
        // unlocks (the overlay becomes touchable again). It sits in its own window so the overlay's window can be
        // FLAG_NOT_TOUCHABLE as a whole.
        fun dp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, ctx.resources.displayMetrics)
        val unlockSize = dp(34f).toInt(); val unlockMargin = dp(3f).toInt()
        val unlock = android.widget.ImageButton(ctx).apply {
            setImageResource(R.drawable.ic_lock_open); contentDescription = "解锁位置和大小"
            scaleType = android.widget.ImageView.ScaleType.CENTER_INSIDE
            background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                setColor(0xE626262B.toInt()); setStroke(dp(0.5f).toInt().coerceAtLeast(1), 0x33FFFFFF)
            }
            val p = dp(8f).toInt(); setPadding(p, p, p, p)
            setOnClickListener { v.setLocked(false) }
        }
        val unlockLp = WindowManager.LayoutParams(
            unlockSize, unlockSize,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            runCatching { WindowManager.LayoutParams::class.java.getField("privateFlags").let { f -> f.setInt(this, f.getInt(this) or PRIVATE_FLAG_NO_MOVE_ANIMATION) } }
        }
        var unlockShown = false
        fun placeUnlock(sw: Int, sh: Int, cardH: Int) {
            unlockLp.x = (shownX + cardW - unlockSize - unlockMargin).coerceIn(0, (sw - unlockSize).coerceAtLeast(0))
            unlockLp.y = (shownY + cardH - unlockSize - unlockMargin).coerceIn(0, (sh - unlockSize).coerceAtLeast(0))
            if (unlockShown && unlock.isAttachedToWindow) wm.updateViewLayout(unlock, unlockLp)
        }
        fun layout() {
            val a = area(); val sw = a.width(); val sh = a.height()
            cardW = cardW.coerceIn((sw * Prefs.MIN_WIDTH).toInt(), sw)
            v.setCardWidth(cardW)
            // captions ≤ 40 %, status ≤ 20 % of the usable height: card + toolbar always fit on screen
            v.setMaxContentHeight((a.height() * MAX_CAPTION_FRAC).toInt(), (a.height() * 0.2f).toInt())
            // measured now at this width (a resize just changed width or caption height; the last layout is stale)
            val cardH = v.measureCardHeight(cardW).coerceAtLeast(1)
            if (bottomY >= 0) cardY = bottomY - cardH
            // cardX / cardY stay what the user chose; only the shown position is clamped (a rotation or a taller card
            // must not overwrite the placement, so rotating back puts the card where it was)
            shownX = cardX.coerceIn(0, sw - cardW)
            shownY = cardY.coerceIn(0, (sh - cardH).coerceAtLeast(0))
            val tbW = if (toolbarShown) v.toolbarWidthPx().coerceAtMost(sw) else 0
            val tbH = if (toolbarShown) v.toolbarHeightPx() else 0
            val tbX = (shownX + (cardW - tbW) / 2).coerceIn(0, sw - tbW)
            // below if it fits, else above if that fits; on a short screen with room on neither side, the roomier
            // side, the toolbar overlapping the card's edge by what is missing (it draws over the card)
            val below = sh - (shownY + cardH); val aboveRoom = shownY
            val above = toolbarShown && tbH > below && (tbH <= aboveRoom || aboveRoom > below)
            val overlap = if (!toolbarShown) 0 else (tbH - if (above) aboveRoom else below).coerceAtLeast(0)
            val left = if (toolbarShown) minOf(shownX, tbX) else shownX
            val right = if (toolbarShown) maxOf(shownX + cardW, tbX + tbW) else shownX + cardW
            v.placeCard(shownX - left, tbX - left, above, overlap)
            lp.x = left; lp.width = right - left
            lp.y = if (above) shownY - (tbH - overlap) else shownY
            if (v.isAttachedToWindow) wm.updateViewLayout(v, lp)
            if (unlockShown) placeUnlock(sw, sh, cardH)
        }
        // rotation / resize: the caption height may not change, so re-fit explicitly from the saved width fraction
        // caption height from the saved fraction (0 = fit the text); kept within the 40 % cap by the view
        fun applyHeight() = v.setCaptionHeight((area().height() * prefs.heightFrac).toInt())
        // Once placed, a card that fits its text and sits in the lower half keeps its bottom edge: new text pushes
        // the lines above it up, and the line being read stays where it is. Higher up it keeps its top edge, so it
        // does not grow off the top of the screen; a fixed height does not grow at all.
        fun anchor() {
            val h = v.measureCardHeight(cardW)
            bottomY = if (prefs.heightFrac == 0f && shownY + h / 2 > area().height() / 2) shownY + h else -1
            layout()
        }
        // where the card is now becomes the saved placement (its bottom edge too, for a card that keeps it)
        fun savePlace() {
            prefs.overlayX = shownX; prefs.overlayY = shownY; prefs.overlayBottom = shownY + v.measureCardHeight(cardW)
            prefs.overlayDisplay = screenId // a placement belongs to the screen it was made on
        }
        // New text: a card that keeps its bottom edge moves its window in the same layout pass as the text grows.
        // (Placed from the top as always: a window placed from the bottom is measured against a parent frame that
        // loses the navigation bar when a full-screen video hides it, and would then sit lower than chosen.)
        relayoutCaptions = { if (bottomY >= 0) layout() }
        var captionH = 0 // px while a resize drag runs
        onDisplayChanged = { cardW = (area().width() * prefs.widthFrac).toInt(); applyHeight(); layout() }
        // gestures start from where the card is shown, and what they end on is the new placement
        v.onMove = { dx, dy -> bottomY = -1; cardX = shownX + dx; cardY = shownY + dy; layout() }
        // a corner drag moves that corner; the opposite edges stay where they are. The whole card rectangle is
        // derived from the fixed edges: the caption height is frozen at what is shown, and a width change that
        // rewraps the status line is measured at the new width, then the caption height absorbs the difference.
        v.onResize = { dx, dy, left, top ->
            bottomY = -1
            val a = area(); val sh = a.height(); val oldW = cardW
            val minW = (a.width() * Prefs.MIN_WIDTH).toInt()
            val oldH = v.measureCardHeight(oldW)
            val fixedTop = shownY; val fixedBottom = shownY + oldH
            val roomW = if (left) shownX + oldW else a.width() - shownX
            cardW = (cardW + if (left) -dx else dx).coerceIn(minW, roomW.coerceAtLeast(minW))
            cardX = if (left) shownX + oldW - cardW else shownX
            if (captionH == 0) captionH = v.captionHeightPx() // start from what is on screen (also when auto)
            val maxCap = (sh * MAX_CAPTION_FRAC).toInt()
            var want = (captionH + if (top) -dy else dy).coerceIn(v.minCaptionPx(), maxCap.coerceAtLeast(v.minCaptionPx()))
            v.setCaptionHeight(want)
            // the card may not grow past the screen edge it is growing toward
            val newH = v.measureCardHeight(cardW)
            val limit = if (top) fixedBottom else sh - fixedTop
            if (newH > limit) { want = (want - (newH - limit)).coerceAtLeast(v.minCaptionPx()); v.setCaptionHeight(want) }
            captionH = want
            cardY = if (top) fixedBottom - v.measureCardHeight(cardW) else fixedTop
            layout()
        }
        v.onMoveEnd = {
            cardX = shownX; cardY = shownY
            prefs.widthFrac = cardW.toFloat() / area().width()
            if (captionH > 0) { prefs.heightFrac = captionH.toFloat() / area().height(); captionH = 0 }
            anchor()
            savePlace()
        }
        v.onStyleChanged = { prefs.setStyle(v.textSp, v.bgAlpha) }
        v.onLockChanged = { locked ->
            // locked: the whole overlay lets touches through; the unlock button is its own touchable window
            lp.flags = if (locked) lp.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                       else lp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
            if (v.isAttachedToWindow) wm.updateViewLayout(v, lp)
            if (locked) {
                val a = area(); placeUnlock(a.width(), a.height(), v.measureCardHeight(cardW).coerceAtLeast(1))
                if (!unlockShown) {
                    runCatching { wm.addView(unlock, unlockLp) }.onSuccess {
                        unlockShown = true; unlockBtn = unlock
                        logInfo("locked: overlay untouchable, unlock button shown on display $screenId")
                    }.onFailure { logWarn("unlock button could not be shown", it) }
                }
            } else if (unlockShown) {
                runCatching { wm.removeView(unlock) }
                unlockShown = false; unlockBtn = null
                logInfo("unlocked: overlay touchable again")
            }
        }
        v.onToolbarShown = { toolbarShown = it; layout() }
        v.onStop = { stopSelf() }
        v.onTogglePause = { togglePause() }
        v.setFinalOnly(prefs.finalOnly)
        v.onToggleMode = { prefs.finalOnly = !prefs.finalOnly } // the listener below updates the button and captions
        v.setShown(prefs.showJa, prefs.showStats)
        v.onToggleJa = { prefs.showJa = !prefs.showJa }
        v.onToggleStats = { prefs.showStats = !prefs.showStats }
        // taller text / toolbar / rotation: pull the window back on screen once the new height is known
        v.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            if (bottom - top != oldBottom - oldTop) v.post { layout() }
        }
        // settings changed on the home screen while subtitles run
        prefListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            when (key) {
                "textSp", "bgAlpha" -> if (prefs.textSp != v.textSp || prefs.bgAlpha != v.bgAlpha)
                    v.applyStyle(prefs.textSp.coerceIn(CaptionOverlayView.MIN_SP, CaptionOverlayView.MAX_SP), prefs.bgAlpha)
                "widthFrac" -> (area().width() * prefs.widthFrac).toInt().let { if (it != cardW) { cardW = it; layout() } }
                // the captions move to the screen the setting now asks for (the session goes on, only the window moves)
                "captionDisplay" -> main.post { if (overlay != null) { removeOverlay(); showOverlay() } }
                "heightFrac" -> if (captionH == 0) { applyHeight(); layout(); anchor(); savePlace() }
                "showJa", "showStats" -> { v.setShown(prefs.showJa, prefs.showStats); session.prefChanged(key) }
                "palette" -> v.setColors(CaptionOverlayView.palette(prefs.palette))
                "finalOnly" -> { v.setFinalOnly(prefs.finalOnly); session.prefChanged(key) }
                // the captions and the translation settings are the session's
                else -> key?.let { session.prefChanged(it) }
            }
        }.also { prefs.listen(it) }
        v.setCardWidth(cardW)
        applyHeight()
        wm.addView(v, lp)
        // a card saved in the lower half comes back with its bottom edge where it was, whatever its text is now
        val savedTop = if (placedHere) prefs.overlayY else -1; val savedBottom = if (placedHere) prefs.overlayBottom else -1
        val saved = savedTop >= 0 && savedBottom >= 0
        if (saved && prefs.heightFrac == 0f && (savedTop + savedBottom) / 2 > area().height() / 2) bottomY = savedBottom
        layout()
        if (!saved) anchor()
    }

    /** Main thread: takes the overlay window off its screen (a move to another screen, or the end of the session). */
    private fun removeOverlay() {
        val v = overlay ?: return
        prefListener?.let { prefs.unlisten(it) }; prefListener = null
        onDisplayChanged = null
        relayoutCaptions = {}
        runCatching { (v.context.getSystemService(WindowManager::class.java) as WindowManager?)?.removeView(v) }
        unlockBtn?.let { b -> runCatching { (b.context.getSystemService(WindowManager::class.java) as WindowManager?)?.removeView(b) } }
        unlockBtn = null
        overlay = null
    }

    /** The locked overlay's unlock button (its own small window), while it is shown. */
    private var unlockBtn: android.widget.ImageButton? = null

    private var onDisplayChanged: (() -> Unit)? = null
    /** After new captions are set: re-places a card that keeps its bottom edge (see showOverlay). */
    private var relayoutCaptions: () -> Unit = {}

    /** true from the start until onDestroy: the screen listener is registered. */
    private var listenScreens = false
    /** The screen the captions are on now ([Prefs.DISPLAY_PHONE_ID]: the phone's). */
    private var shownOn = Prefs.DISPLAY_PHONE_ID
    /**
     * A screen was plugged in or pulled out: the captions go wherever [Prefs.captionDisplay] now asks, if that is a
     * different screen than the one they are on. Adding and removing both land here, and several events can follow
     * one cable, so it only acts on a real change.
     */
    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) { follow() }
        override fun onDisplayRemoved(displayId: Int) { follow() }
        override fun onDisplayChanged(displayId: Int) {}
        private fun follow() {
            if (!listenScreens || overlay == null) return
            val want = targetDisplay()?.displayId ?: Prefs.DISPLAY_PHONE_ID
            if (want == shownOn) return
            logInfo("captions move: display $shownOn → $want")
            removeOverlay(); showOverlay()
        }
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        main.post { onDisplayChanged?.invoke() } // after the new window bounds are in effect
    }

    /** Strong reference: SharedPreferences only keeps listeners weakly. */
    private var prefListener: android.content.SharedPreferences.OnSharedPreferenceChangeListener? = null

    override fun onDestroy() {
        // Never blocks the main thread and never frees native objects: the session thread notices the stop,
        // finishes, waits for the pipeline workers and releases everything itself.
        overlayThread?.interrupt()
        session.stop()
        runCatching { unregisterReceiver(screenOn) }
        if (listenScreens) { getSystemService(DisplayManager::class.java)?.unregisterDisplayListener(displayListener); listenScreens = false }
        running = false; paused = false; ended = false
        removeOverlay()
        super.onDestroy()
    }

    /** Main thread. */
    private fun togglePause() {
        if (ended) return
        val p = !session.paused
        session.setPaused(p); paused = p
        overlay?.setPaused(p)
        getSystemService(NotificationManager::class.java).notify(1, notification())
    }
    private fun notification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("cap", "字幕", NotificationManager.IMPORTANCE_LOW))
        val stop = PendingIntent.getService(
            this, 0, Intent(this, CaptionService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE,
        )
        val pause = PendingIntent.getService(
            this, 2, Intent(this, CaptionService::class.java).setAction(ACTION_PAUSE), PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, "cap")
            .setSmallIcon(R.drawable.ic_stat_caption)
            .setColor(getColor(R.color.brand))
            .setContentTitle(if (paused) "同传字幕已暂停" else "同传字幕运行中")
            .setContentText(if (paused) "声音不再识别；点「继续」接着出字幕" else "点字幕可调整样式；点这里的「停止」结束")
            .setContentIntent(PendingIntent.getActivity(this, 1, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
            .apply { if (!ended) addAction(Notification.Action.Builder(null, if (paused) "继续" else "暂停", pause).build()) }
            .addAction(Notification.Action.Builder(null, "停止", stop).build())
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val TAG = "jpsub"
        /** the app to hear: its uid */
        const val EXTRA_UID = "uid"
        /** WindowManager.LayoutParams.PRIVATE_FLAG_NO_MOVE_ANIMATION (hidden) */
        private const val PRIVATE_FLAG_NO_MOVE_ANIMATION = 0x40

        const val ACTION_STOP = "stop"
        /** flips the running session's pause */
        const val ACTION_PAUSE = "pause"
        /** captions never take more than this part of the usable height, so the toolbar always fits */
        const val MAX_CAPTION_FRAC = 0.4f

        /** true from start until onDestroy (main thread); the home screen uses it to show 开始/停止. */
        @Volatile var running = false
            private set
        /** the running session is paused (main thread); false when none runs */
        @Volatile var paused = false
            private set
        /** the running session ended by itself (its message still shown): nothing to pause (main thread) */
        @Volatile var ended = false
            private set

        fun start(ctx: Context, uid: Int) {
            ctx.startForegroundService(
                Intent(ctx, CaptionService::class.java).putExtra(EXTRA_UID, uid),
            )
        }

        fun togglePause(ctx: Context) {
            if (running) ctx.startService(Intent(ctx, CaptionService::class.java).setAction(ACTION_PAUSE))
        }
        fun stop(ctx: Context) {
            ctx.startService(Intent(ctx, CaptionService::class.java).setAction(ACTION_STOP))
        }
    }
}
