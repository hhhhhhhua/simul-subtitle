package io.github.korenkrita.simulsub

import android.content.Context
import androidx.media3.common.util.UnstableApi

/**
 * Keeps the next [CastSubtitlePlanner.aheadMs] of cast media after the playback position cached on disk, so the subtitle preprocessor
 * always has the audio it needs ready (it decodes from the same cache). For HLS the segments overlapping the window
 * are stored as soon as they appear in the playlist / live archive; for a progressive source the byte range that
 * corresponds to the window (by content length and duration) is stored in bounded pieces. Runs on its own thread.
 */
@UnstableApi
class CastPrefetcher(
    private val context: Context,
    private val source: CastSource,
    private val planner: CastSubtitlePlanner,
    private val log: (String) -> Unit = {},
) {
    @Volatile private var stopped = false
    private val client = LanHttp.client(20)
    private val scope = CastMediaCache.CancelScope(client)
    private var thread: Thread? = null
    /** progressive: content length of the source (from the cache metadata or a probe); -1 = not known yet */
    private var probedLength = -1L
    @Volatile private var lastLogAt = 0L

    fun start() {
        thread = Thread({ run() }, "jpsub-cast-prefetch").apply { isDaemon = true; start() }
    }

    fun stop() {
        stopped = true
        scope.cancel()
        runCatching { thread?.interrupt() }
    }

    private fun sleep(ms: Long) {
        try { Thread.sleep(ms) } catch (_: InterruptedException) {}
    }

    private fun run() {
        val cache = runCatching { CastMediaCache.cache(context) }.getOrNull() ?: return
        while (!stopped) {
            var busy = false
            try {
                val pos = planner.position().coerceAtLeast(0)
                val lim = planner.limitMs()
                val ahead = planner.aheadMs.coerceAtLeast(0)
                val aheadEnd = if (lim == Long.MAX_VALUE) pos + ahead else minOf(pos + ahead, lim)
                when (val s = source) {
                    is CastProgressiveSource -> busy = prefetchProgressive(cache, s.uri, pos, lim)
                    else -> {
                        if (aheadEnd > pos) {
                            for (seg in s.segmentsSnapshot(pos, aheadEnd)) {
                                if (stopped) break
                                if (seg.encrypted) continue
                                val initKey = seg.initUrl?.let { key(it, seg.initByteRangeOffset, seg.initByteRangeLength) }
                                if (seg.initUrl != null && initKey != null && !CastMediaCache.isCached(
                                        cache, seg.initUrl,
                                        if (seg.initByteRangeLength >= 0) seg.initByteRangeOffset.coerceAtLeast(0) else 0L,
                                        seg.initByteRangeLength,
                                    )) {
                                    if (recentlyFailed(initKey)) continue
                                    // init segment first (fMP4), then the media segment
                                    val ok = CastMediaCache.prefetchSegment(
                                        context, scope, seg.initUrl,
                                        seg.initByteRangeOffset, seg.initByteRangeLength,
                                    ) { stopped }
                                    if (!ok) { failed(initKey) } else busy = true
                                }
                                val key = key(seg.url, seg.byteRangeOffset, seg.byteRangeLength)
                                if (CastMediaCache.isCached(
                                        cache, seg.url,
                                        if (seg.byteRangeLength >= 0) seg.byteRangeOffset.coerceAtLeast(0) else 0L,
                                        seg.byteRangeLength,
                                    )) continue
                                if (recentlyFailed(key)) continue
                                val ok = CastMediaCache.prefetchSegment(
                                    context, scope, seg.url, seg.byteRangeOffset, seg.byteRangeLength,
                                ) { stopped }
                                if (!ok) failed(key) else busy = true
                            }
                        }
                    }
                }
            } catch (t: Throwable) {
                if (!stopped) log("cast prefetch: failed ${t.javaClass.simpleName}: ${t.message}")
            }
            if (stopped) break
            // segments / cached spans: check again soon so new live segments are cached as they appear; a full
            // prefetch pass downloads in bounded pieces so position changes and stop are seen quickly
            sleep(if (busy) 20 else 200)
        }
    }

    /** Progressive: caches the bytes from (pos - margin) to (pos + aheadMs + margin), using duration and content length. */
    private fun prefetchProgressive(
        cache: androidx.media3.datasource.cache.SimpleCache,
        url: String,
        posMs: Long,
        lim: Long,
    ): Boolean {
        if (lim == Long.MAX_VALUE || lim <= 0) return false // duration not known yet
        var total = CastMediaCache.contentLength(cache, url)
        if (total <= 0) {
            if (probedLength <= 0) probedLength = CastMediaCache.probeLength(scope, url)
            total = probedLength
        }
        if (total <= 0) return false
        CastMediaCache.setContentLength(cache, url, total)
        if (url.startsWith("file:")) return false
        val duration = lim
        // byte offset estimated from the time fraction; a margin covers container / bitrate variation
        val from = ((posMs - 2_000).coerceAtLeast(0) * total / duration).coerceIn(0, total)
        val to = ((((posMs + planner.aheadMs.coerceAtLeast(0) + 2_000) * total) / duration) + 512 * 1024).coerceIn(from, total)
        if (to <= from) return false
        val r = CastMediaCache.prefetch(context, scope, url, from, to, { stopped }, budgetBytes = 4L * 1024 * 1024)
        if (r == 1) {
            val now = System.currentTimeMillis()
            if (now - lastLogAt > 10_000) {
                lastLogAt = now
                log("cast prefetch: cached ${from / 1024}K-${to / 1024}K of ${total / 1024}K (pos ${posMs / 1000}s)")
            }
        } else if (r < 0) {
            val now = System.currentTimeMillis()
            if (now - lastLogAt > 1_000) {
                lastLogAt = now
                log("cast prefetch: progressive pass failed (${CastMediaCache.lastError}) ${from / 1024}K-${to / 1024}K")
            }
            sleep(200) // failed pass: do not hammer the server
        }
        return r == 0
    }

    private fun key(url: String, offset: Long, length: Long) = "$url|$offset|$length"
    private val failedAt = HashMap<String, Long>()
    private fun failed(key: String) {
        synchronized(failedAt) {
            failedAt[key] = System.currentTimeMillis()
            if (failedAt.size > 500) {
                val cutoff = System.currentTimeMillis() - 60_000
                failedAt.entries.removeAll { it.value < cutoff }
            }
        }
    }
    private fun recentlyFailed(key: String): Boolean = synchronized(failedAt) {
        val t = failedAt[key] ?: return false
        System.currentTimeMillis() - t < 3_000
    }
}
