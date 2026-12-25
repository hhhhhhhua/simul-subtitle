package io.github.korenkrita.simulsub

import android.app.Activity
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.TextView
import android.widget.Toast
import androidx.media3.ui.PlayerView
import io.github.korenkrita.simulsub.dlna.DlnaTransportState

/**
 * Full-screen window for a cast received by [DlnaService]: a Media3 PlayerView with its built-in controls, plus a
 * small caption that names what is being cast (and "正在缓冲…" while it loads). Opened when SetAVTransportURI arrives;
 * stays black with a hint when the service is not playing anything.
 */
class DlnaPlayerActivity : Activity(), DlnaService.Listener {
    private var playerView: PlayerView? = null
    private var status: TextView? = null

    override fun onCastState(state: DlnaTransportState, title: String?, uri: String?) = render(DlnaService.currentEnabled, state, title)
    override fun onCastEnabled(on: Boolean, port: Int, ip: String?) {
        if (!on) { finish(); return }
        render(true, DlnaService.currentState, DlnaService.currentTitle)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val root = FrameLayout(this).apply { setBackgroundColor(android.graphics.Color.BLACK) }
        val pv = PlayerView(this).apply {
            layoutParams = FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
            setShowBuffering(PlayerView.SHOW_BUFFERING_ALWAYS)
        }
        root.addView(pv)
        playerView = pv
        status = TextView(this).apply {
            setTextColor(android.graphics.Color.WHITE); textSize = 14f
            setPadding(24, 24, 24, 24); gravity = android.view.Gravity.CENTER
            layoutParams = FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                android.view.Gravity.BOTTOM)
        }
        root.addView(status)
        // 小化: leave the full-screen window and keep playback going in the service, with a floating icon at the
        // left edge of the screen to restore it
        val dp = resources.displayMetrics.density
        val mini = ImageButton(this).apply {
            setImageResource(R.drawable.ic_minimize)
            contentDescription = "小化播放窗口"
            scaleType = android.widget.ImageView.ScaleType.CENTER_INSIDE
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xB326262B.toInt()); setStroke((dp * 0.5f).toInt().coerceAtLeast(1), 0x33FFFFFF)
            }
            val p = (dp * 8f).toInt(); setPadding(p, p, p, p)
            setOnClickListener { minimize() }
        }
        root.addView(mini, FrameLayout.LayoutParams((dp * 40f).toInt(), (dp * 40f).toInt(), Gravity.TOP or Gravity.END).apply {
            topMargin = (dp * 16f).toInt(); marginEnd = (dp * 12f).toInt()
        })
        setContentView(root)
        DlnaService.currentPlayer?.let { pv.player = it }
        render(DlnaService.currentEnabled, DlnaService.currentState, DlnaService.currentTitle)
    }

    /** Back on a live cast minimizes to the floating icon instead of ending the window outright. */
    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (DlnaService.currentEnabled && DlnaService.currentTitle != null && Settings.canDrawOverlays(this) && DlnaService.enterMini()) {
            playerView?.player = null
            finish()
            return
        }
        @Suppress("DEPRECATION") super.onBackPressed()
    }

    /** Hides this window and leaves playback to the service; a floating icon at the left edge restores it. */
    private fun minimize() {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "需要悬浮窗权限才能小化", Toast.LENGTH_SHORT).show(); return
        }
        if (DlnaService.enterMini()) {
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
    }

    override fun onStop() {
        super.onStop()
        DlnaService.removeListener(this)
    }

    private fun render(enabled: Boolean, state: DlnaTransportState, title: String?) {
        val s = status ?: return
        s.text = if (!enabled) "投屏接收没有在运行。请在「设置 › 记录 › 投屏接收（DLNA）」里打开。"
        else when (state) {
            DlnaTransportState.NO_MEDIA_PRESENT -> "没有正在投屏的内容。在手机或电脑的「投屏」里选择「同传字幕」。"
            DlnaTransportState.TRANSITIONING -> "正在加载：${title ?: "投屏内容"}"
            DlnaTransportState.PLAYING, DlnaTransportState.PAUSED_PLAYBACK -> title ?: "投屏内容"
            else -> "${title ?: "投屏内容"}（已停止）"
        }
        s.visibility = if (enabled && state == DlnaTransportState.PLAYING) View.GONE else View.VISIBLE
    }
}
