package io.github.korenkrita.simulsub

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.hardware.display.DisplayManager
import android.os.IBinder
import android.os.ParcelFileDescriptor
import io.github.korenkrita.simulsub.priv.IPrivCapture
import rikka.shizuku.Shizuku
import rikka.sui.Sui
import java.io.BufferedInputStream
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Captures one app's playback with root / shell privilege instead of MediaProjection + RECORD_AUDIO.
 *
 * The work is done by [io.github.korenkrita.simulsub.priv.PrivCapture], which registers its own loopback audio
 * policy mix matching the chosen app's uid (the public playback-capture API cannot match a uid; an app that opted
 * out of capture by others is still heard). Registering needs CAPTURE_MEDIA_OUTPUT + MODIFY_AUDIO_ROUTING, held by
 * root and shell only. Two ways to reach that identity, in order:
 *  1. Shizuku / Sui: a user service ([io.github.korenkrita.simulsub.priv.PrivCaptureService]) runs in a process
 *     Shizuku starts as shell (uid 2000, adb) or root (uid 0, Sui/Shizuku started with root); it returns the read
 *     end of a pipe of framed PCM over binder.
 *  2. Root: `su` runs the dex shipped in assets/priv/priv-capture.dex under app_process; its stdout is the same
 *     framed PCM, stderr its events ("ready", "level …", "end …"), stdin its "stop".
 * The list of running apps for the picker comes from the same privileged side: the app's own uid cannot see other
 * apps' players nor, on newer Android, other apps' processes.
 */
object PrivCaptureClient {
    /** One running app the user can pick; [playing] = a media player of it is playing right now. */
    data class App(val uid: Int, val pid: Int, val pkg: String, val name: String, val label: String, val playing: Boolean) {
        val title: String get() = if (playing) "$label · 正在播放" else label
    }

    /** One display with the apps running on it (package/activity pairs, as the privileged side sees them). */
    data class Screen(val id: Int, val name: String, val flags: Int, val width: Int, val height: Int,
                      /** true = reports EDID product info (internal, HDMI / USB-C); false = virtual (OneStep, cast). */
                      val edid: Boolean,
                      /** "pkg" to "activity": the top activity of each visible task on the display. */
                      val apps: List<Pair<String, String>>,
                      /** "pkg" to the launcher label, as the privileged (shell / root) side resolves it. */
                      val labels: Map<String, String> = emptyMap()) {
        /** An app running on this display whose top activity is the OneStep main screen. */
        val hasOneStep: Boolean get() = apps.any { (pkg, act) ->
            (pkg.contains("onestep", true) || pkg.contains("sangluo", true) || pkg.contains("coloros.onestep", true)) &&
                act.substringAfterLast('.').contains("MainActivity", true)
        }
        val isVirtual: Boolean get() = !edid || name.contains("OneStep", true) || name.contains("virtual", true)
    }

    /** How the privileged side is reached now. */
    enum class Mode { SHIZUKU, ROOT, NONE }

    private const val REQ_PERMISSION = 4211
    private const val DEX_MAIN = "io.github.korenkrita.simulsub.priv.PrivCapture"
    private const val DEX_ASSET = "priv/priv-capture.dex"

    @Volatile private var mode = Mode.NONE
    @Volatile private var modeReason = "还没准备好"
    val currentMode: Mode get() = mode
    val currentReason: String get() = modeReason

    /** Shizuku or Sui is installed, running, and knows this app. */
    val shizukuAvailable: Boolean get() = runCatching { Shizuku.pingBinder() && !Shizuku.isPreV11() }.getOrDefault(false)

    /** Shizuku/Sui is available and has been granted to this app. */
    val shizukuReady: Boolean get() = runCatching {
        shizukuAvailable && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

    /** Shizuku/Sui refused for good (the user chose "don't ask again"). */
    val shizukuDeniedForever: Boolean get() = runCatching {
        shizukuAvailable && !shizukuReady && Shizuku.shouldShowRequestPermissionRationale()
    }.getOrDefault(false)

    /** Called on the main thread with the user's answer to [requestShizukuPermission]. */
    @Volatile var onPermissionResult: ((granted: Boolean) -> Unit)? = null
    @Volatile private var permListenerAdded = false
    private val permListener = Shizuku.OnRequestPermissionResultListener { code, result ->
        if (code == REQ_PERMISSION) onPermissionResult?.invoke(result == PackageManager.PERMISSION_GRANTED)
    }

    /** Pops Shizuku's / Sui's permission prompt for this app (once; the user's answer comes via the provider). */
    fun requestShizukuPermission() {
        runCatching {
            if (!permListenerAdded) { Shizuku.addRequestPermissionResultListener(permListener); permListenerAdded = true }
            Shizuku.requestPermission(REQ_PERMISSION)
        }
    }

    /** Whether a `su` command can be run; one short-lived process, call off the main thread. */
    fun hasRoot(): Boolean = runCatching {
        val p = ProcessBuilder("su", "-c", "true").redirectErrorStream(true).start()
        p.waitFor(1500, TimeUnit.MILLISECONDS) && p.exitValue() == 0
    }.getOrDefault(false)

    /** Sui needs its binder requested once per process; ShizukuProvider asks for Shizuku on its own. */
    fun initSui(ctx: Context) {
        runCatching { if (!Sui.isSui()) Sui.init(ctx.packageName) }
    }

    /**
     * Re-reads which side to use: Shizuku/Sui with permission, else root. Sets [currentMode] / [currentReason];
     * call off the main thread (may start `su`).
     */
    fun prepare(ctx: Context): Mode {
        initSui(ctx)
        if (shizukuReady) { mode = Mode.SHIZUKU; modeReason = ""; return mode }
        if (hasRoot()) { mode = Mode.ROOT; modeReason = ""; return mode }
        mode = Mode.NONE
        modeReason = when {
            !shizukuAvailable -> "Shizuku / Sui 没在运行，也没有 root 权限"
            !shizukuReady -> "还没允许本应用使用 Shizuku"
            else -> "没有 root 权限"
        }
        return mode
    }

    // ---- the app list ---------------------------------------------------------------------------------------

    /** Blocks (off the main thread): the apps running now, playing ones first. Empty when the side is not set up. */
    fun listApps(ctx: Context): List<App> {
        if (prepare(ctx) == Mode.NONE) return emptyList()
        if (mode == Mode.SHIZUKU) runCatching { listViaShizuku() }.getOrNull()?.let { return it }
        if (mode == Mode.ROOT || hasRoot()) runCatching { listViaRoot(ctx) }.getOrNull()?.let { return it }
        return emptyList()
    }

    private fun parseApps(rows: List<String>): List<App> = rows.mapNotNull { row ->
        val f = row.split('\t')
        if (f.size < 6) return@mapNotNull null
        val uid = f[0].toIntOrNull() ?: return@mapNotNull null
        App(uid, f[1].toIntOrNull() ?: 0, f[2], f[3], f[4], f[5] == "1")
    }

    private fun listViaShizuku(): List<App> = synchronized(lock) {
        val svc = bindService() ?: error("Shizuku 特权服务没有启动")
        val token = svc.requestApps()
        val end = System.currentTimeMillis() + 4000
        while (!svc.appsDone(token) && System.currentTimeMillis() < end) Thread.sleep(20)
        parseApps(svc.apps(token).toList())
    }

    private fun listViaRoot(ctx: Context): List<App> {
        val dex = extractDex(ctx)
        val p = ProcessBuilder("su", "-c", "CLASSPATH=$dex /system/bin/app_process /system/bin $DEX_MAIN --apps")
            .redirectErrorStream(true).start()
        val rows = mutableListOf<String>()
        var failure: String? = null
        try {
            p.inputStream.bufferedReader().forEachLine { l ->
                when {
                    l.startsWith("app\t") -> rows += l.removePrefix("app\t")
                    l.startsWith("apps_error ") -> failure = l.removePrefix("apps_error ")
                }
            }
            if (!p.waitFor(6, TimeUnit.SECONDS)) failure = failure ?: "列出正在运行的 App 超时"
        } finally { runCatching { p.destroy() } }
        failure?.let { error(it) }
        return parseApps(rows)
    }

    // ---- displays -------------------------------------------------------------------------------------------

    @Volatile private var cached: List<Screen> = emptyList()

    /** The last display list with apps from the privileged side (empty until one is read). */
    val cachedScreens: List<Screen> get() = cached

    /**
     * Every display the captions can go on: the privileged list (all displays, virtual included, with the apps
     * running on each), or — before Shizuku / root is ready — only what [DisplayManager] reports, without apps.
     * Call off the main thread when the privileged side may need to start `su`.
     */
    fun screens(ctx: Context): List<Screen> {
        val viaPriv = runCatching { listDisplays(ctx) }.getOrNull()?.takeIf { it.isNotEmpty() }
        if (viaPriv != null) { cached = viaPriv; return viaPriv }
        return localScreens(ctx)
    }

    /** The displays this app can see without privilege, merged with the last privileged app list; never blocks. */
    fun quickScreens(ctx: Context): List<Screen> = mergeLocal(ctx, cached)

    private fun localScreens(ctx: Context): List<Screen> {
        val dm = ctx.getSystemService(DisplayManager::class.java) ?: return emptyList()
        return dm.getDisplays().filter { it.isValid }.map { d ->
            val product = runCatching { d.deviceProductInfo != null }.getOrDefault(false)
            Screen(d.displayId, d.name ?: "", d.flags, d.width, d.height, product, emptyList())
        }
    }

    /** Displays from [DisplayManager] with the apps from [known] (a privileged list read earlier), matched by id. */
    private fun mergeLocal(ctx: Context, known: List<Screen>): List<Screen> {
        val byId = known.associateBy { it.id }
        return localScreens(ctx).map { local ->
            val k = byId[local.id] ?: return@map local
            local.copy(apps = k.apps, labels = k.labels)
        }
    }

    /** Blocks (off the main thread): every display (internal, external, virtual) with the visible apps on each. */
    fun listDisplays(ctx: Context): List<Screen> {
        if (prepare(ctx) == Mode.NONE) return emptyList()
        if (mode == Mode.SHIZUKU) runCatching { listDisplaysViaShizuku() }.getOrNull()?.let { return it }
        if (mode == Mode.ROOT || hasRoot()) runCatching { listDisplaysViaRoot(ctx) }.getOrNull()?.let { return it }
        return emptyList()
    }

    private fun parseDisplays(rows: List<String>): List<Screen> = rows.mapNotNull { row ->
        if (!row.startsWith("display\t")) return@mapNotNull null
        val f = row.split('\t')
        if (f.size < 7) return@mapNotNull null
        val id = f[1].toIntOrNull() ?: return@mapNotNull null
        val flags = f[2].toIntOrNull() ?: 0
        val w = f[3].toIntOrNull() ?: 0
        val h = f[4].toIntOrNull() ?: 0
        val edid = f[5] == "1"
        // each app: "pkg/activity" then its label (the helper's next field; empty when it could not be resolved)
        val apps = mutableListOf<Pair<String, String>>()
        val labels = mutableMapOf<String, String>()
        var i = 7
        while (i < f.size) {
            val comp = f[i].trim(); i++
            val label = if (i < f.size) f[i].trim() else ""
            val slash = comp.indexOf('/')
            if (slash > 0) {
                val pkg = comp.substring(0, slash)
                val act = comp.substring(slash + 1)
                apps.add(pkg to act)
                if (label.isNotEmpty()) labels[pkg] = label
            }
        }
        Screen(id, f[6], flags, w, h, edid, apps, labels)
    }

    private fun listDisplaysViaShizuku(): List<Screen> = synchronized(lock) {
        val svc = bindService() ?: error("Shizuku 特权服务没有启动")
        val token = svc.requestDisplays()
        val end = System.currentTimeMillis() + 4000
        while (!svc.displaysDone(token) && System.currentTimeMillis() < end) Thread.sleep(20)
        parseDisplays(svc.displays(token).toList())
    }

    private fun listDisplaysViaRoot(ctx: Context): List<Screen> {
        val dex = extractDex(ctx)
        val p = ProcessBuilder("su", "-c", "CLASSPATH=$dex /system/bin/app_process /system/bin $DEX_MAIN --displays")
            .redirectErrorStream(true).start()
        val rows = mutableListOf<String>()
        var failure: String? = null
        try {
            p.inputStream.bufferedReader().forEachLine { l ->
                when {
                    l.startsWith("display\t") -> rows += l
                    l.startsWith("displays_error ") -> failure = l.removePrefix("displays_error ")
                }
            }
            if (!p.waitFor(6, TimeUnit.SECONDS)) failure = failure ?: "列出显示器超时"
        } finally { runCatching { p.destroy() } }
        failure?.let { error(it) }
        return parseDisplays(rows)
    }

    // ---- the capture ----------------------------------------------------------------------------------------

    /**
     * Starts capturing app [uid]; blocks until the record is running (the session thread) and returns its source.
     * Throws with a message for the user when it cannot start.
     */
    fun open(ctx: Context, uid: Int): AudioSource {
        var first: Throwable? = null
        if (mode == Mode.SHIZUKU || (mode == Mode.NONE && shizukuReady)) {
            try {
                val (input, stop) = openViaShizuku(uid)
                return PrivAudioSource(input, null, stop)
            } catch (e: Throwable) { first = e }
        }
        if (mode == Mode.ROOT || hasRoot()) {
            try {
                val (input, reason) = openViaRoot(ctx, uid)
                return PrivAudioSource(input, reason)
            } catch (e: Throwable) { if (first == null) first = e }
        }
        throw IllegalStateException(first?.message?.takeIf { it.isNotBlank() } ?: currentReason)
    }

    private fun openViaShizuku(uid: Int): Pair<InputStream, () -> Unit> {
        synchronized(lock) {
            val svc = bindService() ?: error("Shizuku 特权服务没有启动")
            val rec: ParcelFileDescriptor = try {
                svc.start(uid)
            } catch (e: Throwable) {
                // a remote exception's message is the helper's ("registerAudioPolicy failed: …")
                throw IllegalStateException(e.message?.substringAfterLast(": ")?.takeIf { it.isNotBlank() } ?: "无法开始采集")
            }
            val input: InputStream = object : InputStream() {
                private val inner = FileInputStream(rec.fileDescriptor)
                override fun read(): Int = inner.read()
                override fun read(b: ByteArray, off: Int, len: Int): Int = inner.read(b, off, len)
                override fun close() { runCatching { inner.close() }; runCatching { rec.close() } }
            }
            val stop: () -> Unit = {
                // the pipe is closed by now, so the service's loop ends by itself; stop() awaits it and frees the record
                runCatching { if (svc.asBinder().pingBinder()) svc.stop() }
            }
            return input to stop
        }
    }

    private fun openViaRoot(ctx: Context, uid: Int): Pair<InputStream, (() -> String?)?> {
        val dex = extractDex(ctx)
        val p = ProcessBuilder("su", "-c", "CLASSPATH=$dex /system/bin/app_process /system/bin $DEX_MAIN $uid").start()
        val ready = CountDownLatch(1)
        val errTail = ArrayDeque<String>()
        val firstLine = java.util.concurrent.atomic.AtomicReference<String?>()
        Thread({
            try {
                p.errorStream.bufferedReader().forEachLine { l ->
                    synchronized(errTail) { errTail.addLast(l); while (errTail.size > 8) errTail.removeFirst() }
                    if (firstLine.compareAndSet(null, l)) ready.countDown()
                }
            } catch (_: Throwable) { }
            ready.countDown()
        }, "priv-root-err").apply { isDaemon = true }.start()
        ready.await(8, TimeUnit.SECONDS)
        val first = firstLine.get()
        if (first != "ready") {
            runCatching { p.destroy() }
            throw IllegalStateException(first?.removePrefix("end ")?.takeIf { it.isNotBlank() && it != "end" }
                ?: "没有 root 权限或 app_process 启动失败")
        }
        val input: InputStream = object : InputStream() {
            private val inner = p.inputStream
            override fun read(): Int = inner.read()
            override fun read(b: ByteArray, off: Int, len: Int): Int = inner.read(b, off, len)
            override fun close() {
                // "stop" ends the record at once; closing stdin (the process is gone) does the same
                runCatching { p.outputStream.write("stop\n".toByteArray()); p.outputStream.flush() }
                runCatching { inner.close() }
                runCatching { p.outputStream.close() }
                // the helper releases its policy on its own; a process still there after a second is killed
                if (runCatching { p.waitFor(1, TimeUnit.SECONDS) }.getOrDefault(false)) return
                runCatching { p.destroy() }
            }
        }
        val reason: () -> String? = {
            // the stream ended before the user stopped it: what the helper's last "end …" said
            val last = synchronized(errTail) { errTail.lastOrNull { it.startsWith("end ") } }?.removePrefix("end ")
            if (last == null || last == "ok") null else "⚠ 采集停止了：$last"
        }
        return input to reason
    }

    /** The dex asset, extracted once into the app's private files (the helper reads it from there). */
    private fun extractDex(ctx: Context): String {
        val dir = java.io.File(ctx.filesDir, "priv").apply { mkdirs() }
        val f = java.io.File(dir, "priv-capture.dex")
        if (!f.isFile || f.length() == 0L) {
            val part = java.io.File(dir, "priv-capture.dex.part")
            ctx.assets.open(DEX_ASSET).use { ins -> part.outputStream().use { ins.copyTo(it) } }
            if (!part.renameTo(f)) { part.copyTo(f, overwrite = true); part.delete() }
        }
        return f.absolutePath
    }

    // ---- the Shizuku user service ---------------------------------------------------------------------------

    private val lock = Any()
    @Volatile private var service: IPrivCapture? = null
    @Volatile private var serviceWait: CountDownLatch? = null

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            service = if (binder != null && binder.pingBinder()) IPrivCapture.Stub.asInterface(binder) else null
            serviceWait?.countDown()
        }
        override fun onServiceDisconnected(name: ComponentName?) { service = null }
    }

    private fun serviceArgs() = Shizuku.UserServiceArgs(
        ComponentName(BuildConfig.APPLICATION_ID, "io.github.korenkrita.simulsub.priv.PrivCaptureService")
    ).daemon(false).processNameSuffix("priv").debuggable(false).version(BuildConfig.VERSION_CODE).tag("simulsub-priv")

    /** Unbinds the user service (the process Shizuku started is torn down with it). */
    fun unbind() {
        runCatching { Shizuku.unbindUserService(serviceArgs(), connection, true) }
        service = null
    }

    /** Binds the user service if needed and waits for its binder. Call under [lock]. */
    private fun bindService(): IPrivCapture? {
        service?.let { if (it.asBinder().pingBinder()) return it }
        val l = CountDownLatch(1)
        serviceWait = l
        service = null
        runCatching { Shizuku.bindUserService(serviceArgs(), connection) }.onFailure { return null }
        if (!l.await(8, TimeUnit.SECONDS)) return null
        return service
    }

    // ---- the PCM stream --------------------------------------------------------------------------------------

    /**
     * Framed PCM from either side: int32 sample count, int64 capture time of the block's last sample ([monoMs]
     * clock), one byte (1 = HAL timestamp used, 0 = read time), then the samples as little-endian float32. [read]
     * fills the session's frame from consecutive blocks, keeping what is left for the next call.
     */
    class PrivAudioSource(private val input: InputStream, private val reason: (() -> String?)? = null,
                          private val onClose: (() -> Unit)? = null) : AudioSource {
        private val bin = BufferedInputStream(input, 1 shl 16)
        private var rest = FloatArray(0)
        private var restAt = 0L
        private var restEst = true
        @Volatile private var cancelled = false
        @Volatile private var lastAt = 0L
        @Volatile private var lastEst = true
        @Volatile private var ended: String? = null

        override fun read(frame: FloatArray): Long {
            var off = 0
            while (off < frame.size) {
                if (cancelled) return -1
                if (rest.isEmpty()) {
                    if (!readBlock()) return -1
                }
                val n = minOf(rest.size, frame.size - off)
                System.arraycopy(rest, 0, frame, off, n)
                off += n
                rest = if (n == rest.size) FloatArray(0) else rest.copyOfRange(n, rest.size)
                lastAt = restAt; lastEst = restEst
            }
            return lastAt
        }

        /** Reads one block into [rest]; false at the end of the stream. */
        private fun readBlock(): Boolean {
            val head = ByteArray(13)
            if (!readFully(head, 13)) return false
            val bb = ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN)
            val count = bb.int
            restAt = bb.long
            restEst = bb.get().toInt() == 0
            if (count <= 0 || count > 16_000) return false
            val data = ByteArray(count * 4)
            if (!readFully(data, data.size)) return false
            val fb = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
            val out = FloatArray(count)
            for (i in 0 until count) out[i] = fb.float
            rest = out
            return true
        }

        private fun readFully(b: ByteArray, len: Int): Boolean {
            var off = 0
            while (off < len) {
                if (cancelled) return false
                val n = try { bin.read(b, off, len - off) } catch (_: IOException) { -1 }
                if (n < 0) return false
                off += n
            }
            return true
        }

        override val estimated get() = lastEst
        override fun endReason(): String? = ended ?: reason?.invoke()
        override fun close() {
            runCatching { bin.close() }
            runCatching { onClose?.invoke() }
        }
        override fun cancel() { cancelled = true; runCatching { bin.close() } }
    }
}
