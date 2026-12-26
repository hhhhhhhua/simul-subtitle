package io.github.korenkrita.simulsub

import androidx.media3.common.util.UriUtil
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist

/** Where the subtitle preprocessor gets the audio of a cast: a progressive file, an HLS VOD playlist, or a live HLS stream. */
@UnstableApi
sealed class CastSource {
    abstract val live: Boolean
    /**
     * Segments overlapping [startMs, endMs) of the cast timeline, in order. For a live stream this blocks (polling the
     * archive the player's playlist updates feed) until the stream has arrived that far, calling [onEdge] with the live
     * edge. Null when cancelled.
     */
    abstract fun segmentsFor(startMs: Long, endMs: Long, cancelled: () -> Boolean, onEdge: (Long) -> Unit): List<CastSegment>?
    /** Live: content arrived up to this timeline position (ms); VOD: Long.MAX_VALUE. */
    abstract fun edgeMs(): Long
    /**
     * Segments overlapping [fromMs, toMs) the source knows about right now, without waiting for live content
     * (the prefetcher caches them). Empty for a progressive source.
     */
    abstract fun segmentsSnapshot(fromMs: Long, toMs: Long): List<CastSegment>
}

@UnstableApi
class CastProgressiveSource(val uri: String) : CastSource() {
    override val live = false
    override fun segmentsFor(startMs: Long, endMs: Long, cancelled: () -> Boolean, onEdge: (Long) -> Unit) = emptyList<CastSegment>()
    override fun edgeMs() = Long.MAX_VALUE
    override fun segmentsSnapshot(fromMs: Long, toMs: Long): List<CastSegment> = emptyList()
}

@UnstableApi
class CastVodHlsSource(private val segments: List<CastSegment>) : CastSource() {
    override val live = false
    override fun segmentsFor(startMs: Long, endMs: Long, cancelled: () -> Boolean, onEdge: (Long) -> Unit): List<CastSegment> =
        segments.filter { it.endMs > startMs && it.startMs < endMs }
    override fun edgeMs() = Long.MAX_VALUE
    override fun segmentsSnapshot(fromMs: Long, toMs: Long): List<CastSegment> =
        segments.filter { it.endMs > fromMs && it.startMs < toMs }.sortedBy { it.startMs }
}

/**
 * A live HLS stream on the player's own period timeline: a playlist snapshot at window base [baseMs] (the window's
 * `positionInFirstPeriodUs` in ms) puts its segments at base + relative start. The player's tracker refreshes the
 * playlist, and [observe] is called with each snapshot so segments that slide out of the live window stay available in
 * an archive for preprocessing windows longer than the window itself.
 */
@UnstableApi
class CastLiveHlsSource : CastSource() {
    override val live = true
    private var edgeMs = 0L
    private val archive = LinkedHashMap<String, CastSegment>()

    /** Adds the segments of [pl] (at window base [baseMs]) to the archive and advances the live edge. */
    @Synchronized
    fun observe(pl: HlsMediaPlaylist, baseMs: Long) {
        for (s in hlsSegments(pl, baseMs * 1000)) {
            val key = s.url + "|" + s.startMs
            if (!archive.containsKey(key)) archive[key] = s
        }
        val e = baseMs + pl.durationUs / 1000
        if (e > edgeMs) edgeMs = e
        if (archive.size > 2000) {
            val cutoff = edgeMs - 20 * 60_000L
            val it = archive.entries.iterator()
            while (it.hasNext()) {
                val v = it.next().value
                if (v.endMs < cutoff) it.remove()
            }
        }
    }

    @Synchronized
    override fun edgeMs(): Long = edgeMs

    @Synchronized
    override fun segmentsSnapshot(fromMs: Long, toMs: Long): List<CastSegment> =
        archive.values.filter { it.endMs > fromMs && it.startMs < toMs }.sortedBy { it.startMs }

    override fun segmentsFor(startMs: Long, endMs: Long, cancelled: () -> Boolean, onEdge: (Long) -> Unit): List<CastSegment>? {
        while (true) {
            if (cancelled()) return null
            val e = edgeMs()
            onEdge(e)
            if (e >= endMs) {
                synchronized(this) {
                    return archive.values.filter { it.endMs > startMs && it.startMs < endMs }.sortedBy { it.startMs }
                }
            }
            try {
                Thread.sleep(80)
            } catch (_: InterruptedException) {
                return null
            }
        }
    }
}

/** The segments of [pl] on the cast timeline: [baseUs] plus each segment's relative start. */
@UnstableApi
fun hlsSegments(pl: HlsMediaPlaylist, baseUs: Long): List<CastSegment> {
    val out = ArrayList<CastSegment>(pl.segments.size)
    for (s in pl.segments) {
        if (s.hasGapTag) continue
        val startUs = baseUs + s.relativeStartTimeUs
        val endUs = startUs + s.durationUs
        val init = s.initializationSegment
        val encrypted = s.fullSegmentEncryptionKeyUri != null || s.drmInitData != null ||
            init?.fullSegmentEncryptionKeyUri != null || init?.drmInitData != null
        out.add(CastSegment(
            url = UriUtil.resolveToUri(pl.baseUri, s.url).toString(),
            initUrl = init?.let { UriUtil.resolveToUri(pl.baseUri, it.url).toString() },
            initByteRangeOffset = init?.byteRangeOffset ?: -1L,
            initByteRangeLength = init?.byteRangeLength ?: -1L,
            byteRangeOffset = s.byteRangeOffset,
            byteRangeLength = s.byteRangeLength,
            startMs = Math.floorDiv(startUs, 1000L),
            endMs = Math.floorDiv(endUs, 1000L),
            encrypted = encrypted,
        ))
    }
    return out
}
