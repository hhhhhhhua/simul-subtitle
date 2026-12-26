package io.github.korenkrita.simulsub

import android.content.Context
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.cache.CacheDataSink
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.ContentMetadata
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.datasource.okhttp.OkHttpDataSource
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File

/**
 * The disk cache of cast media, shared by the player and the subtitle preprocessor (the player reads what the
 * prefetcher stored; what the preprocessor decodes is stored too). [CastPrefetcher] keeps the next 120 s after the
 * playback position cached. SimpleCache allows one instance per directory, hence the process singleton.
 */
@UnstableApi
object CastMediaCache {
    /** A little more than the 120 s the planner processes ahead. */
    private const val MAX_BYTES = 768L * 1024 * 1024

    @Volatile private var cache: SimpleCache? = null
    /** last download error of [prefetch], for the log */
    @Volatile var lastError: String? = null

    fun cache(context: Context): SimpleCache {
        cache?.let { return it }
        synchronized(this) {
            cache?.let { return it }
            val app = context.applicationContext
            val dir = File(app.cacheDir, "cast-media")
            // a cache left by an older layout (or a corrupted one) must not keep the service from starting
            val c = runCatching {
                SimpleCache(dir, LeastRecentlyUsedCacheEvictor(MAX_BYTES), StandaloneDatabaseProvider(app))
            }.getOrElse {
                runCatching { dir.deleteRecursively() }
                SimpleCache(dir, LeastRecentlyUsedCacheEvictor(MAX_BYTES), StandaloneDatabaseProvider(app))
            }
            cache = c
            return c
        }
    }

    /**
     * An OkHttp client whose running requests can all be cancelled at once (a worker's decoder / the prefetcher).
     * [client] must be owned by this scope (a fresh client, not one shared with another scope: cancelAll cancels
     * every request of its dispatcher).
     */
    class CancelScope(val client: OkHttpClient) {
        private val factory = Call.Factory { request: Request -> client.newCall(request) }

        /** Cancels every request in flight on [client] (completed calls are no longer tracked by OkHttp). */
        fun cancel() {
            runCatching { client.dispatcher.cancelAll() }
        }

        /** OkHttp call factory for this scope. */
        fun okFactory() = factory

        internal fun track(@Suppress("UNUSED_PARAMETER") c: Call) {}
    }

    /**
     * A [CacheDataSource.Factory] over the cache: reads a cached span when there is one, otherwise downloads from the
     * network into the cache. [scope] cancels running downloads.
     */
    fun dataSourceFactory(context: Context, client: OkHttpClient): CacheDataSource.Factory =
        dataSourceFactory(context, CancelScope(client))

    fun dataSourceFactory(context: Context, scope: CancelScope): CacheDataSource.Factory {
        val c = cache(context)
        val upstream = DefaultDataSource.Factory(context, OkHttpDataSource.Factory(scope.okFactory()))
        val f = CacheDataSource.Factory()
            .setCache(c)
            .setUpstreamDataSourceFactory(upstream)
            .setCacheWriteDataSinkFactory(CacheDataSink.Factory().setCache(c).setFragmentSize(5L * 1024 * 1024))
        return f
    }

    /**
     * A read-only view of the cache for readers (the subtitle decoder): a cached span is read from disk, anything
     * missing comes straight from the network without taking a hole lock or writing — so readers never block the
     * single writer ([CastPrefetcher]) and never leave a half-written span behind.
     */
    fun readerDataSourceFactory(context: Context, scope: CancelScope): CacheDataSource.Factory {
        val c = cache(context)
        val upstream = DefaultDataSource.Factory(context, OkHttpDataSource.Factory(scope.okFactory()))
        return CacheDataSource.Factory()
            .setCache(c)
            .setUpstreamDataSourceFactory(upstream)
            .setCacheWriteDataSinkFactory(null)
    }

    /** True when the whole [offset, offset + length) span (length -1 = to the end, needs the content length) is cached. */
    fun isCached(c: SimpleCache, url: String, offset: Long, length: Long): Boolean = runCatching {
        if (length >= 0) c.isCached(url, offset, length)
        else {
            val total = ContentMetadata.getContentLength(c.getContentMetadata(url))
            total > 0 && c.isCached(url, offset, total - offset)
        }
    }.getOrDefault(false)

    /** Records the content length of [url] in the cache metadata (so length -1 reads know where the data ends). */
    fun setContentLength(c: SimpleCache, url: String, length: Long) {
        if (length <= 0) return
        runCatching {
            val m = androidx.media3.datasource.cache.ContentMetadataMutations()
            androidx.media3.datasource.cache.ContentMetadataMutations.setContentLength(m, length)
            c.applyContentMetadataMutations(url, m)
        }
    }

    /** Content length of [url] as far as the cache knows it, or -1. */
    fun contentLength(c: SimpleCache, url: String): Long = runCatching {
        ContentMetadata.getContentLength(c.getContentMetadata(url))
    }.getOrDefault(-1L)

    /** Asks the server for the content length of [url] (a one-byte range request); -1 when it does not say. */
    fun probeLength(scope: CancelScope, url: String): Long {
        if (!url.startsWith("http://") && !url.startsWith("https://")) return -1L
        val req = Request.Builder().url(url).header("Range", "bytes=0-0").build()
        val call = scope.client.newCall(req)
        scope.track(call)
        return try {
            call.execute().use { resp ->
                val total = resp.header("Content-Range")?.substringAfterLast('/')?.trim()?.toLongOrNull()
                when {
                    total != null && total > 0 -> total
                    resp.code == 200 -> resp.body?.contentLength()?.takeIf { it > 0 } ?: -1L
                    else -> -1L
                }
            }
        } catch (t: Throwable) {
            -1L
        }
    }

    /**
     * Downloads the missing bytes of [url] in [from, toExclusive) into the cache (cached parts are skipped). Blocks
     * until done, cancelled by [scope], or [stop] true. Returns 1 when the whole range is cached, 0 when the byte
     * budget (or stop) ended the pass with progress made, -1 when the download failed.
     */
    fun prefetch(
        context: Context,
        scope: CancelScope,
        url: String,
        from: Long,
        toExclusive: Long,
        stop: () -> Boolean,
        budgetBytes: Long = Long.MAX_VALUE,
    ): Int {
        if (toExclusive <= from) return 1
        var budget = budgetBytes
        val c = cache(context)
        val factory = dataSourceFactory(context, scope)
        fun cachedRanges(): List<Pair<Long, Long>> {
            val spans = runCatching { c.getCachedSpans(url).toList() }.getOrDefault(emptyList())
            val out = ArrayList<Pair<Long, Long>>()
            for (s in spans) {
                if (s.length <= 0) continue
                val a = s.position
                val b = s.position + s.length
                if (b <= from || a >= toExclusive) continue
                out.add(maxOf(a, from) to minOf(b, toExclusive))
            }
            out.sortBy { it.first }
            return out
        }
        var cursor = from
        while (cursor < toExclusive && !stop()) {
            var moved = true
            while (moved) {
                moved = false
                for ((a, b) in cachedRanges()) {
                    if (cursor in a until b) { cursor = b; moved = true; break }
                }
            }
            if (cursor >= toExclusive) break
            var holeEnd = toExclusive
            for ((a, _) in cachedRanges()) if (a > cursor && a < holeEnd) holeEnd = a
            // bounded chunks: stop/seek and the decoder waiting on a span are not held up behind a huge download
            val chunkEnd = minOf(holeEnd, cursor + minOf(2L * 1024 * 1024, budget.coerceAtLeast(64L * 1024)))
            budget -= (chunkEnd - cursor)
            val spec = DataSpec.Builder().setUri(url).setPosition(cursor).setLength(chunkEnd - cursor).build()
            val ds = factory.createDataSource()
            var got = 0L
            var closeErr: Throwable? = null
            var closeErrs = ""
            try {
                ds.open(spec)
                val buf = ByteArray(64 * 1024)
                while (!stop()) {
                    val n = ds.read(buf, 0, buf.size)
                    if (n < 0) break
                    got += n
                }
            } catch (t: Throwable) {
                lastError = "${t.javaClass.simpleName}: ${t.message} after $got"
                closeErr = t
                return -1
            } finally {
                if (closeErr == null) closeErr = runCatching { ds.close() }.exceptionOrNull()
                if (closeErr != null) closeErrs = "close ${closeErr.javaClass.simpleName}: ${closeErr.message} cause=${closeErr.cause}"
            }
            if (stop()) return 0
            if (cachedRanges().none { cursor in it.first until it.second }) {
                val spans = runCatching { c.getCachedSpans(url).map { "${it.position}+${it.length}" } }.getOrDefault(emptyList())
                lastError = "cache did not store $cursor-${chunkEnd} got=$got spans=$spans $closeErrs"
                return -1
            }
            cursor = chunkEnd
            if (budget <= 0) return if (cursor >= toExclusive) 1 else 0
        }
        if (stop()) return 0
        val covered = cachedRanges().fold(from) { acc, (a, b) -> if (a <= acc) maxOf(acc, b) else acc }
        return if (covered >= toExclusive) 1 else 0
    }

    /** Caches the whole resource [url] (an HLS segment, optional byte range) in the cache. */
    fun prefetchSegment(
        context: Context,
        scope: CancelScope,
        url: String,
        offset: Long,
        length: Long,
        stop: () -> Boolean,
    ): Boolean {
        val c = cache(context)
        if (isCached(c, url, if (length >= 0) maxOf(0L, offset) else 0L, length)) return true
        val spec = DataSpec.Builder()
            .setUri(url)
            .setPosition(if (length >= 0 && offset > 0) offset else 0L)
            .setLength(if (length >= 0) length else -1L)
            .build()
        val ds = dataSourceFactory(context, scope).createDataSource()
        return try {
            ds.open(spec)
            val buf = ByteArray(64 * 1024)
            while (!stop()) {
                if (ds.read(buf, 0, buf.size) < 0) break
            }
            !stop()
        } catch (t: Throwable) {
            false
        } finally {
            runCatching { ds.close() }
        }
    }
}
