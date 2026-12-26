package io.github.korenkrita.simulsub

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.DefaultTimeBar
import androidx.media3.ui.PlayerView
import androidx.media3.ui.TimeBar
import io.github.korenkrita.simulsub.dlna.DlnaTransportState

/**
 * Full-screen window for a cast received by [DlnaService]: a Media3 PlayerView with its built-in controls, plus a
 * small caption that names what is being cast (and "正在缓冲…" while it loads). Opened when SetAVTransportURI arrives;
 * stays black with a hint when the service is not playing anything.
 *
 * The preprocessed subtitles of the cast are shown bottom-centre over the video, styled with the subtitle look
 * from the settings (字幕配色, 文字大小, 背景浓淡) and keeping up to 投屏字幕显示行数 (default 2) lines, updated as the player's
 * position moves. While preprocessing holds playback the status line says so.
 */
@androidx.annotation.OptIn(UnstableApi::class)
class DlnaPlayerActivity : Activity(), DlnaService.Listener {
    private var playerView: PlayerView? = null
    private var status: TextView? = null
    private var subtitleBox: LinearLayout? = null
    private var preSwitch: android.widget.Switch? = null
    /** the PlayerView's built-in progress bar: processed ranges are drawn on it as red vertical lines (ad markers) */
    private var timeBar: TimeBar? = null
    private val main = Handler(Looper.getMainLooper())
    private val prefs by lazy { Prefs(this) }
    private var shownKey: String = ""
    private var shownStyle: String = ""
    private var enabled: Boolean = false
    private var state: DlnaTransportState = DlnaTransportState.NO_MEDIA_PRESENT
    private var title: String? = null
    /** marker list last given to the progress bar: tracks whether markers are currently shown */
    private var shownMarkers: String = ""

    private val ticker = object : Runnable {
        override fun run() {
            renderSubtitles()
            renderPreprocessSwitch()
            renderProgressMarkers()
            render(DlnaService.currentEnabled, DlnaService.currentState, DlnaService.currentTitle)
            main.postDelayed(this, TICK_MS)
        }
    }

    override fun onCastState(state: DlnaTransportState, title: String?, uri: String?) {
        render(DlnaService.currentEnabled, state, title)
        renderSubtitles()
    }
    override fun onCastEnabled(on: Boolean, port: Int, ip: String?) {
        if (!on) { finish(); return }
        render(true, DlnaService.currentState, DlnaService.currentTitle)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        val pv = PlayerView(this).apply {
            layoutParams = FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
            setShowBuffering(PlayerView.SHOW_BUFFERING_ALWAYS)
        }
        root.addView(pv)
        playerView = pv
        // preprocessed subtitles: bottom centre, above the controls
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL or Gravity.BOTTOM
        }
        subtitleBox = box
        root.addView(box, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
            bottomMargin = (dp(64f)).toInt()
            leftMargin = (dp(16f)).toInt(); rightMargin = (dp(16f)).toInt()
        })
        status = TextView(this).apply {
            setTextColor(Color.WHITE); textSize = 14f
            setPadding(24, 24, 24, 24); gravity = Gravity.CENTER
            layoutParams = FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM)
        }
        root.addView(status)
        // 小化: leave the full-screen window and keep playback going in the service, with a floating icon at the
        // left edge of the screen to restore it
        val mini = ImageButton(this).apply {
            setImageResource(R.drawable.ic_minimize)
            contentDescription = "小化播放窗口"
            scaleType = android.widget.ImageView.ScaleType.CENTER_INSIDE
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xB326262B.toInt()); setStroke((dp(0.5f)).toInt().coerceAtLeast(1), 0x33FFFFFF)
            }
            val p = dp(8f).toInt(); setPadding(p, p, p, p)
            setOnClickListener { minimize() }
        }
        root.addView(mini, FrameLayout.LayoutParams(dp(40f).toInt(), dp(40f).toInt(), Gravity.TOP or Gravity.END).apply {
            topMargin = dp(16f).toInt(); marginEnd = dp(12f).toInt()
        })
        // 视频旋转: each tap turns the picture 90° clockwise (0 → 90 → 180 → 270), shown next to the minimize button
        val rotate = ImageButton(this).apply {
            setImageResource(R.drawable.ic_rotate)
            contentDescription = "旋转视频画面（每次 90°）"
            scaleType = android.widget.ImageView.ScaleType.CENTER_INSIDE
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xB326262B.toInt()); setStroke((dp(0.5f)).toInt().coerceAtLeast(1), 0x33FFFFFF)
            }
            val p = dp(8f).toInt(); setPadding(p, p, p, p)
            setOnClickListener { rotateVideo(90) }
        }
        root.addView(rotate, FrameLayout.LayoutParams(dp(40f).toInt(), dp(40f).toInt(), Gravity.TOP or Gravity.END).apply {
            topMargin = dp(16f).toInt(); marginEnd = dp(64f).toInt()
        })
        // 预处理字幕开关: turns subtitle preprocessing on / off for the cast now playing (applied at once, saved).
        // A platform Switch: this window uses the platform Material theme (MaterialSwitch needs an AppCompat theme).
        val pre = android.widget.Switch(this).apply {
            text = "预处理字幕"
            textSize = 13f
            setTextColor(Color.WHITE)
            isChecked = prefs.dlnaPreprocessOn
            val tint = android.content.res.ColorStateList.valueOf(0xFFFF3B30.toInt())
            thumbTintList = tint
            setOnCheckedChangeListener { _, v ->
                if (prefs.dlnaPreprocessOn == v) return@setOnCheckedChangeListener
                prefs.dlnaPreprocessOn = v
                DlnaService.setPreprocessOn(v)
                Toast.makeText(this@DlnaPlayerActivity, if (v) "已开启字幕预处理" else "已关闭字幕预处理：不处理、不等待，直接播放", Toast.LENGTH_SHORT).show()
            }
        }
        preSwitch = pre
        root.addView(pre, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.END).apply {
            topMargin = dp(16f).toInt(); marginEnd = dp(112f).toInt()
        })
        setContentView(root)
        DlnaService.currentPlayer?.let { pv.player = it }
        render(DlnaService.currentEnabled, DlnaService.currentState, DlnaService.currentTitle)
        renderSubtitles()
    }

    /**
     * The built-in progress bar ([R.id.exo_progress] of media3's PlayerControlView) inside [root]. The controller
     * (and with it the bar) is inflated lazily when a player is attached; once found it is remembered. With the
     * ad markers both red, the processed-range lines stay red on the played and the unplayed part of the bar.
     */
    private fun findTimeBar(root: ViewGroup): TimeBar? {
        timeBar?.let { return it }
        val v = root.findViewById<View?>(androidx.media3.ui.R.id.exo_progress) ?: return null
        val tb = v as? TimeBar ?: return null
        (v as? DefaultTimeBar)?.apply {
            setAdMarkerColor(Color.RED)
            setPlayedAdMarkerColor(Color.RED)
        }
        timeBar = tb
        return tb
    }

    /** Keeps the switch in step with the saved 预处理开关 (it may have been changed on the settings page). */
    private fun renderPreprocessSwitch() {
        val sw = preSwitch ?: return
        val on = prefs.dlnaPreprocessOn
        if (sw.isChecked != on) sw.isChecked = on // the listener ignores a value that already matches the pref
    }

    /**
     * Marks the processed (preprocessed) ranges on the progress bar with red vertical lines. The bar's ad markers
     * are used: a marker at each processed range's end (in the player's timeline; live casts are shifted to the
     * player's window). Played and unplayed markers are both red, so a marker stays red behind the playhead.
     */
    private fun renderProgressMarkers() {
        val root = playerView ?: return
        val tb = findTimeBar(root) ?: return
        val p = DlnaService.currentPlayer
        val pl = DlnaService.currentPlanner
        if (p == null || pl == null || p.mediaItemCount == 0) {
            if (shownMarkers.isNotEmpty()) { shownMarkers = ""; tb.setAdGroupTimesMs(longArrayOf(), booleanArrayOf(), 0) }
            return
        }
        val duration = p.duration
        if (duration == androidx.media3.common.C.TIME_UNSET || duration <= 0) return
        val tl = p.currentTimeline
        val w = if (tl.isEmpty()) null else tl.getWindow(0, androidx.media3.common.Timeline.Window())
        val shiftMs = if (w != null) w.positionInFirstPeriodUs / 1000 - DlnaService.currentLiveE0Ms else 0L
        val markers = ArrayList<Long>()
        if (prefs.dlnaPreprocessOn) {
            for (r in pl.processedRanges()) {
                val t = if (DlnaService.currentLive) r.endMs - shiftMs else r.endMs
                if (t > 0 && t < duration) markers.add(t)
            }
        }
        val arr = markers.toLongArray()
        // the controller re-applies its own (empty) ad group list whenever it updates, so the markers are set again
        // every tick; when there is nothing to mark and the bar is already clean, leave it alone
        if (arr.isEmpty()) {
            if (shownMarkers.isNotEmpty()) { shownMarkers = ""; tb.setAdGroupTimesMs(longArrayOf(), booleanArrayOf(), 0) }
            return
        }
        shownMarkers = arr.joinToString(",")
        val played = BooleanArray(arr.size)
        for (i in arr.indices) played[i] = true // stay red (played ad marker colour) as the playhead passes
        tb.setAdGroupTimesMs(arr, played, arr.size)
    }

    private fun dp(v: Float): Float = v * resources.displayMetrics.density

    /**
     * Shows the cues active at the player's position, in the same look as the subtitle overlay: the palette's text
     * colour on its background at 背景浓淡, at 文字大小, keeping as many lines as the cast subtitle setting says
     * (投屏字幕显示行数, 投屏页 settings; default 2).
     */
    private fun renderSubtitles() {
        val box = subtitleBox ?: return
        val lines = prefs.dlnaCapLines.coerceIn(Prefs.DLNA_MIN_LINES, Prefs.DLNA_MAX_LINES)
        val cues = if (DlnaService.currentEnabled) DlnaService.subtitleLines(lines) else emptyList()
        val palette = CaptionOverlayView.palette(prefs.palette)
        val sp = prefs.textSp.coerceIn(CaptionOverlayView.MIN_SP, CaptionOverlayView.MAX_SP)
        val alpha = prefs.bgAlpha.coerceIn(0f, 1f)
        val key = cues.joinToString("\n") { it.text }
        val style = "${palette.id}|$sp|$alpha|$lines"
        if (key == shownKey && style == shownStyle) return
        shownKey = key
        shownStyle = style
        box.removeAllViews()
        if (cues.isEmpty()) return
        val padH = dp(18f).toInt(); val padV = dp(10f).toInt()
        val cardBg = GradientDrawable().apply {
            cornerRadius = dp(12f)
            setColor(palette.bg and 0x00FFFFFF or ((alpha * 255).toInt().coerceIn(0, 255) shl 24))
            setStroke(dp(0.5f).toInt().coerceAtLeast(1), if (palette.shadow && alpha >= 0.2f) 0x1AFFFFFF else 0)
        }
        val tv = TextView(this).apply {
            text = cues.joinToString("\n") { it.text }
            textSize = sp
            setTextColor(palette.zh)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            gravity = Gravity.CENTER
            setLineSpacing(dp(2f), 1f)
            if (palette.shadow) setShadowLayer(dp(if (alpha < 0.2f) 4f else 3f), 0f, dp(1f), 0xEE000000.toInt())
            setPadding(padH, padV, padH, padV)
            background = cardBg
        }
        box.addView(tv, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.CENTER_HORIZONTAL
        })
    }

    /** The picture rotation is kept in the service: 90° clockwise per tap, kept across minimize / restore, reset for
     *  a new cast. Only the displayed picture changes; the cast state the control point sees is unaffected. */
    private fun rotateVideo(delta: Int) {
        val next = (DlnaService.rotation + delta) % 360
        DlnaService.rotateVideo(next)
        Toast.makeText(this, "画面已旋转 $next°", Toast.LENGTH_SHORT).show()
    }

    /** The display this window is on (the main app's display when it is on a secondary screen). */
    private fun currentDisplayId(): Int = runCatching { window.decorView.display?.displayId }.getOrNull() ?: 0

    /** Back on a live cast minimizes to the floating icon instead of ending the window outright. */
    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (DlnaService.currentEnabled && DlnaService.currentTitle != null && DlnaService.enterMini(currentDisplayId())) {
            playerView?.player = null
            finish()
            return
        }
        @Suppress("DEPRECATION") super.onBackPressed()
    }

    /** Hides this window, pauses playback, and returns to the app (its page shows the floating icon to restore). */
    private fun minimize() {
        if (DlnaService.enterMini(currentDisplayId())) {
            playerView?.player = null
            finish()
        } else {
            Toast.makeText(this, "投屏接收没有在运行，无法小化", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onStart() {
        super.onStart()
        DlnaService.addListener(this)
        DlnaService.clearMini() // the window itself is the restore target now
        render(DlnaService.currentEnabled, DlnaService.currentState, DlnaService.currentTitle)
        main.removeCallbacks(ticker)
        main.post(ticker)
    }

    override fun onStop() {
        super.onStop()
        main.removeCallbacks(ticker)
        DlnaService.removeListener(this)
    }

    private fun render(enabled: Boolean, state: DlnaTransportState, title: String?) {
        this.enabled = enabled; this.state = state; this.title = title
        val s = status ?: return
        val waiting = if (enabled) DlnaService.preprocessMessage() else null
        s.text = if (!enabled) "投屏接收没有在运行。请在「设置 › 记录 › 投屏接收（DLNA）」里打开。"
        else if (waiting != null) waiting
        else when (state) {
            DlnaTransportState.NO_MEDIA_PRESENT -> "没有正在投屏的内容。在手机或电脑的「投屏」里选择「同传字幕」。"
            DlnaTransportState.TRANSITIONING -> "正在加载：${title ?: "投屏内容"}"
            DlnaTransportState.PLAYING, DlnaTransportState.PAUSED_PLAYBACK -> title ?: "投屏内容"
            else -> "${title ?: "投屏内容"}（已停止）"
        }
        s.visibility = if (enabled && state == DlnaTransportState.PLAYING && waiting == null) View.GONE else View.VISIBLE
    }

    companion object {
        private const val TICK_MS = 120L
    }
}
