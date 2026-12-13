package io.github.korenkrita.simulsub

import android.content.Context
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * Downloads the [AsrModels] that do not ship with the app into its files directory (asr/[id]/file) and checks each
 * file against its pinned size and SHA-256. The state is kept in memory and reported to the settings list, which
 * draws it.
 */
object ModelStore {
    /** Where a download of [m] is now. */
    enum class State { MISSING, DOWNLOADING, INSTALLED, FAILED }

    class Progress(val done: Long, val total: Long) {
        val fraction: Float get() = if (total <= 0) 0f else (done.toFloat() / total).coerceIn(0f, 1f)
    }

    private val states = ConcurrentHashMap<String, State>()
    private val progress = ConcurrentHashMap<String, Progress>()
    private val failure = ConcurrentHashMap<String, String>()

    fun state(filesRoot: File, m: AsrModels.Model): State = when {
        m.builtIn -> State.INSTALLED
        states[m.id] == State.DOWNLOADING -> State.DOWNLOADING
        // presence and size only: the download checked every byte's hash before it landed, and this runs while drawing
        AsrModels.present(filesRoot, m) -> State.INSTALLED
        states[m.id] == State.FAILED -> State.FAILED
        else -> State.MISSING
    }

    fun progress(id: String): Progress? = progress[id]
    fun error(id: String): String? = failure[id]

    /** Downloads [m] in the background (nothing when it is installed or already downloading). [onChange] is called on
     *  the calling thread after each file and at the end. */
    fun download(ctx: Context, m: AsrModels.Model, onChange: () -> Unit) {
        // one download per model at a time; two different models may go together (they write to different folders)
        if (m.builtIn || states[m.id] == State.DOWNLOADING || AsrModels.present(ctx.filesDir, m)) return
        states[m.id] = State.DOWNLOADING; progress[m.id] = Progress(0, m.files.sumOf { it.size }); onChange()
        Thread({
            try {
                val dir = AsrModels.modelDir(ctx.filesDir, m)
                dir.mkdirs()
                var done = 0L
                for (f in m.files) {
                    val out = File(dir, f.name)
                    if (out.isFile && out.length() == f.size && out.sha256() == f.sha256) {
                        done += f.size; progress[m.id] = Progress(done, m.files.sumOf { it.size }); onChange(); continue
                    }
                    val part = File(dir, "${f.name}.part")
                    fetch(f.url, part) { n -> progress[m.id] = Progress(done + n, m.files.sumOf { it.size }) }
                    if (part.length() != f.size || part.sha256() != f.sha256) {
                        part.delete()
                        throw IOException("${f.name} 下载后校验不对")
                    }
                    if (!part.renameTo(out)) { part.delete(); throw IOException("${f.name} 保存失败") }
                    done += f.size; progress[m.id] = Progress(done, m.files.sumOf { it.size }); onChange()
                }
                states[m.id] = State.INSTALLED
            } catch (e: Throwable) {
                failure[m.id] = e.message ?: e.javaClass.simpleName
                states[m.id] = State.FAILED
            } finally {
                progress.remove(m.id)
                onChange()
            }
        }, "asr-download-${m.id}").apply { isDaemon = true; start() }
    }

    /** [url] into [to], reporting the bytes written so far through [onProgress] (called often: keep it cheap). */
    private fun fetch(url: String, to: File, onProgress: (Long) -> Unit) {
        val c = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 20_000; readTimeout = 60_000; instanceFollowRedirects = true
            setRequestProperty("User-Agent", "SimulSub/${BuildConfig.VERSION_NAME}")
        }
        try {
            if (c.responseCode != HttpURLConnection.HTTP_OK) throw IOException("HTTP ${c.responseCode}")
            c.inputStream.use { input ->
                to.outputStream().use { out ->
                    val buf = ByteArray(1 shl 16)
                    var n = 0L
                    while (true) {
                        val r = input.read(buf)
                        if (r < 0) break
                        out.write(buf, 0, r); n += r; onProgress(n)
                    }
                }
            }
        } finally { c.disconnect() }
    }
}

private fun File.sha256(): String {
    val md = MessageDigest.getInstance("SHA-256")
    inputStream().use { input ->
        val buf = ByteArray(1 shl 16)
        while (true) {
            val n = input.read(buf)
            if (n <= 0) break
            md.update(buf, 0, n)
        }
    }
    return md.digest().joinToString("") { "%02x".format(it) }
}
