package io.github.korenkrita.simulsub

/**
 * One subtitle line generated for a cast video, on its media timeline in milliseconds (see [CastSubtitlePlanner]).
 * [source] is the recognized text (the spoken language), [text] the line shown to the viewer (the translation, or
 * [source] when no translator is set up). [endMs] is how long the line stays on screen, not how long it was processed.
 */
class CastCue(val startMs: Long, val endMs: Long, val source: String, val text: String)

/**
 * Plans the subtitle preprocessing of one DLNA cast: which range of the media timeline is processed next, when
 * playback may start or continue, and which cues are on screen at a position.
 *
 * Rules (the media timeline is in milliseconds; for a live stream 0 is the live edge when the cast started, so the
 * content already in the first playlist is negative):
 * - At the start, a window of [preprocessMs] + one chunk ([startWindowMs]) from the start position is preprocessed
 *   completely before playback is allowed ("preprocess first, then play"). A live stream has to wait until that much
 *   of it has arrived ([updateLiveEdge]); it waits for [effPreprocess] only (no extra chunk), because its live window
 *   is short: a longer window would slide out of the player's live window before it is processed.
 * - A seek to an unprocessed position opens a gate at that position: the same [preprocessMs] window is preprocessed
 *   (only the parts not already processed) before playback may continue there.
 * - A seek to an already processed position is allowed at once and never processes that range again.
 * - While playing, ranges ahead are preprocessed up to [aheadMs] beyond the current position, in chunks of [chunkMs];
 *   a live stream uses short chunks (about one live segment, [LIVE_CHUNK_MS]) and hands a freshly arrived segment out
 *   at once, so the workers split the arrived audio between them and playback does not wait long for new content.
 * - Playback is only allowed at a processed position ([playAllowed]); the player pauses when the processed range
 *   ends ([openGate]) until the next window is done. On a live stream this is strict too (no subtitles, no play):
 *   the preprocessing window is capped to the live window (minus a margin), the ahead work uses short live chunks
 *   (about one live segment, [LIVE_CHUNK_MS]) so a continuation gate clears quickly, and a continuation gate
 *   ([openGate] with partial) only waits for what has arrived.
 * - With [bypass] set (the preprocessing switch is off) nothing is gated: playback is always allowed, seeks never
 *   wait and [nextRange] hands out nothing.
 *
 * All methods are thread-safe: the player's UI thread drives position/seek, the preprocessing worker asks for ranges.
 */
class CastSubtitlePlanner(
    val preprocessMs: Long,
    val aheadMs: Long = DEFAULT_AHEAD_MS,
    val chunkMs: Long = DEFAULT_CHUNK_MS,
    val live: Boolean = false,
    durationMs: Long = -1L,
    /** how many ranges may be processed at the same time (并行处理数); 1 = one range at a time */
    val maxParallel: Int = 1,
) {
    /** A half-open range [startMs, endMs) of the media timeline. */
    class Range(val startMs: Long, val endMs: Long) {
        val lengthMs: Long get() = endMs - startMs
        override fun equals(other: Any?): Boolean = other is Range && other.startMs == startMs && other.endMs == endMs
        override fun hashCode(): Int = (startMs * 31 + endMs).toInt()
        override fun toString(): String = "[$startMs,$endMs)"
    }

    private var durationMs = durationMs
    /** live: how much of the stream has arrived, on the normalized timeline (0 = live edge at cast start) */
    private var liveEdgeMs = 0L
    /** live: length of the player's live window (initial playlist), 0 = unknown */
    private var liveWindowMs = 0L
    private var positionMs = 0L
    /** the preprocessing switch is off: no gate ever opens, no range is handed out, playback is always allowed */
    @Volatile private var bypass = false
    private val processed = ArrayList<Range>()
    private val cues = ArrayList<CastCue>()
    /** set while playback at this position waits for preprocessing (start, a seek to an unprocessed spot, or the end of the processed range) */
    private var gateStartMs: Long? = null
    /** live: a continuation gate (playback ran out of processed content) needs only what has arrived, not a full window */
    private var gatePartial = false
    private val inFlight = ArrayList<Range>()
    /** every completed range with its extended end (a worker may process past the requested end to finish a sentence) */
    private val completed = ArrayList<Range>()

    init {
        seek(0L)
    }

    private fun limit(): Long = when {
        live -> liveEdgeMs
        durationMs > 0 -> durationMs
        else -> Long.MAX_VALUE
    }

    /**
     * The preprocessing window actually used: [preprocessMs], except on a live stream whose window is shorter than
     * that (playback must stay inside the live window, so the window is capped to the window length minus a margin).
     */
    private fun effPreprocess(): Long {
        if (!live || liveWindowMs <= 0) return preprocessMs
        val cap = maxOf(1_000L, liveWindowMs - LIVE_WINDOW_MARGIN_MS)
        return minOf(preprocessMs, cap, liveWindowMs)
    }

    /**
     * The window a start gate (the cast's start) waits for: [effPreprocess] plus at least one chunk, so the first
     * chunk of ahead work is already done when playback begins (the next chunk takes a while to process).
     */
    private fun startWindowMs(): Long {
        val w = effPreprocess()
        val extra = maxOf(chunkMs, minOf(w, MIN_GATE_CHUNK_MS))
        return addCap(w, extra, Long.MAX_VALUE)
    }

    /**
     * The window a gate at [g] waits for: [startWindowMs] at the start of a VOD cast, [effPreprocess] elsewhere. A
     * live stream always waits for [effPreprocess] (its window is already capped to the live window minus a margin):
     * the live window is short, so a gate must clear quickly or the playback position slides out of it.
     */
    private fun gateWindowMs(g: Long): Long = when {
        live -> effPreprocess()
        g != 0L -> effPreprocess()
        else -> startWindowMs()
    }

    /** The preprocessing switch: with [on] false nothing is preprocessed and playback is never gated. */
    @Synchronized
    fun setBypass(on: Boolean) {
        bypass = on
        if (on) { gateStartMs = null; gatePartial = false }
    }

    @Synchronized
    fun bypass(): Boolean = bypass

    /** Live: end of the content processed without a gap from the start (the frontier subtitles are ready up to). */
    private fun liveFrontier(): Long {
        var end = 0L
        for (r in processed) {
            if (r.startMs > end) break
            if (r.endMs > end) end = r.endMs
        }
        return end
    }

    private fun addCap(a: Long, b: Long, cap: Long): Long {
        val s = if (a > Long.MAX_VALUE - b) Long.MAX_VALUE else a + b
        return if (cap == Long.MAX_VALUE) s else minOf(s, cap)
    }

    /** VOD: the media duration became known. */
    @Synchronized
    fun setDuration(ms: Long) {
        if (live || ms <= 0) return
        durationMs = ms
        maybeClearGate()
    }

    /** Live: content up to [edgeMs] (normalized timeline) has arrived. Monotonic. */
    @Synchronized
    fun updateLiveEdge(edgeMs: Long) {
        if (!live) return
        if (edgeMs > liveEdgeMs) liveEdgeMs = edgeMs
        maybeClearGate()
    }

    /** Live: the length of the player's live window (how far behind the live edge playback may be). */
    @Synchronized
    fun setLiveWindow(windowMs: Long) {
        if (live && windowMs > 0) liveWindowMs = windowMs
    }

    @Synchronized
    fun liveEdge(): Long = liveEdgeMs

    /** The media end the planner can process up to: VOD duration (Long.MAX_VALUE when unknown), live edge. */
    @Synchronized
    fun limitMs(): Long = limit()

    /** The preprocessing window used for gates and live continuation (see [effPreprocess]). */
    @Synchronized
    fun windowMs(): Long = effPreprocess()

    @Synchronized
    fun position(): Long = positionMs

    @Synchronized
    fun gateOpen(): Boolean = gateStartMs != null

    @Synchronized
    fun gateStart(): Long? = gateStartMs

    /** True while a live continuation gate is open (playback caught up with the processed content on a live stream). */
    @Synchronized
    fun isLiveContinuationGate(): Boolean = live && gatePartial && gateStartMs != null

    /** True when [posMs] lies inside a processed range. */
    @Synchronized
    fun isProcessed(posMs: Long): Boolean = processed.any { posMs >= it.startMs && posMs < it.endMs }

    /**
     * The player (re)starts at [posMs] (a seek, or the cast's start). @return true when playback may start there at
     * once (the position is already processed, or the media has ended); false when a preprocessing gate was opened.
     * [partial]: live only: the gate clears as soon as what has arrived in the window is processed (a continuation of
     * a live stream that slid out of the live window), instead of waiting for the whole window to arrive.
     */
    @Synchronized
    fun seek(posMs: Long, partial: Boolean = false): Boolean {
        val lim = limit()
        var p = posMs.coerceAtLeast(0)
        if (lim != Long.MAX_VALUE) p = minOf(p, lim)
        positionMs = p
        if (!live && lim != Long.MAX_VALUE && p >= lim) { gateStartMs = null; gatePartial = false; return true }
        if (bypass || isProcessed(p)) { gateStartMs = null; gatePartial = false; return true }
        gateStartMs = p
        gatePartial = partial && live
        return false
    }

    /**
     * The playback position moved to [posMs] (called while playing and paused). If it is outside the processed ranges
     * and no gate is open, one opens here so that unprocessed content is never played.
     */
    @Synchronized
    fun onPosition(posMs: Long) {
        val lim = limit()
        var p = posMs.coerceAtLeast(0)
        if (lim != Long.MAX_VALUE) p = minOf(p, lim)
        positionMs = p
        if (bypass || gateStartMs != null) return
        if (!live && lim != Long.MAX_VALUE && p >= lim) return
        if (!isProcessed(p)) {
            gateStartMs = p
            gatePartial = live // live: playback caught up with what was processed; continue with what has arrived
        }
    }

    /**
     * Opens a gate at [posMs] (the player pauses before the processed range ends). [partial]: live continuation —
     * the gate clears once everything that has arrived in the window is processed, instead of waiting for a full
     * [preprocessMs] of stream to arrive (the start and a seek to an unprocessed spot use the full window).
     */
    @Synchronized
    fun openGate(posMs: Long = positionMs, partial: Boolean = false) {
        val lim = limit()
        var p = posMs.coerceAtLeast(0)
        if (lim != Long.MAX_VALUE) p = minOf(p, lim)
        positionMs = p
        if (bypass) return
        if (!live && lim != Long.MAX_VALUE && p >= lim) return
        if (gateStartMs == null) {
            gateStartMs = p
            gatePartial = partial && live
        } else if (!partial) {
            gatePartial = false
        }
    }

    /** True when playback at [posMs] is allowed: no gate is open and the position is processed (or the media ended). */
    @Synchronized
    fun playAllowed(posMs: Long = positionMs): Boolean {
        if (bypass) return true
        if (gateStartMs != null) return false
        if (!live && durationMs > 0 && posMs >= durationMs) return true
        return isProcessed(posMs)
    }

    /** VOD: true when [ms] is at or past the known media end (nothing is left to play after it). */
    @Synchronized
    fun endsAtOrBefore(ms: Long): Boolean = !live && durationMs > 0 && ms >= durationMs

    /** How much processed content remains from [posMs] before the processed range ends (0 when it is not processed). */
    @Synchronized
    fun remainingCoveredMs(posMs: Long = positionMs): Long {
        val r = processed.firstOrNull { posMs >= it.startMs && posMs < it.endMs } ?: return 0L
        return r.endMs - posMs
    }

    /**
     * True when the range currently in flight already covers the unprocessed part of the open gate's window: the
     * worker should be left to finish it instead of being preempted (which would throw its work away and repeat it).
     */
    @Synchronized
    fun inFlightCoversGate(): Boolean {
        if (inFlight.isEmpty()) return false
        val g = gateStartMs ?: return false
        val lim = limit()
        val fullEnd = addCap(g, gateWindowMs(g), Long.MAX_VALUE)
        // a live continuation gate only needs [continuationNeedMs] of processed content from the position (see
        // [maybeClearGate]): a range in flight covering that much is left alone instead of being preempted
        val rawEnd = if (live && gatePartial) {
            if (lim <= g) return false
            addCap(g, minOf(fullEnd - g, continuationNeedMs()), Long.MAX_VALUE)
        } else {
            if (live && lim < fullEnd) return false
            fullEnd
        }
        val end = if (lim == Long.MAX_VALUE) rawEnd else minOf(rawEnd, lim)
        if (end <= g) return false
        val gaps = unprocessedGaps(g, end, processed)
        if (gaps.isEmpty()) return true
        return gaps.all { coveredByInFlight(it.first, it.second) }
    }

    /** True when the union of ranges in flight covers [from, to). */
    private fun coveredByInFlight(from: Long, to: Long): Boolean {
        var cursor = from
        for (r in inFlight.sortedBy { it.startMs }) {
            if (r.endMs <= cursor) continue
            if (r.startMs > cursor) return false
            cursor = maxOf(cursor, r.endMs)
            if (cursor >= to) return true
        }
        return cursor >= to
    }

    /**
     * The next range the preprocessing worker should process, or null when there is nothing to do now (everything up
     * to the ahead limit is done, or a live stream has not arrived that far yet). The returned range is in flight until
     * [complete] or [abort].
     */
    @Synchronized
    fun nextRange(): Range? {
        if (bypass) return null
        if (inFlight.size >= maxParallel) return null
        while (true) {
            val lim = limit()
            val g = gateStartMs
            if (g != null) {
                val rawEnd = addCap(g, gateWindowMs(g), Long.MAX_VALUE)
                if (live) {
                    if (gatePartial) {
                        if (lim <= g) return null // nothing at the gate's position yet
                    } else if (lim < rawEnd) return null // wait for the live stream to reach the end of the window
                }
                val end = if (lim == Long.MAX_VALUE) rawEnd else minOf(rawEnd, lim)
                if (end <= g) {
                    if (!live) { gateStartMs = null; gatePartial = false; continue }
                    return null
                }
                if (unprocessedGaps(g, end, processed).isEmpty()) {
                    gateStartMs = null; gatePartial = false; continue
                }
                // a range in flight may already be processing (part of) the window: only hand out what is unclaimed
                val gap = firstUncovered(g, end)
                if (gap != null) {
                    // with several workers the gate's window is shared between them, so background playback starts sooner
                    val gateChunk = if (maxParallel <= 1) gap.second - gap.first
                        else maxOf(MIN_GATE_CHUNK_MS, (rawEnd - g + maxParallel - 1) / maxParallel)
                    val r = Range(gap.first, minOf(gap.second, addCap(gap.first, gateChunk, lim)))
                    if (r.endMs <= r.startMs) return null
                    inFlight.add(r)
                    return r
                }
                // the gate window is already being processed by other workers: this one is free to work ahead
            }
            // live: playback may run ahead of the preprocessing; the ahead work continues from the processed frontier
            val from = if (live) minOf(positionMs, liveFrontier()) else positionMs
            if (lim != Long.MAX_VALUE && from >= lim) return null
            val targetEnd = addCap(from, aheadMs, lim)
            if (targetEnd <= from) return null
            val gap = firstUncovered(from, targetEnd) ?: return null
            // Do not chase tiny slivers as the position advances: start a new ahead chunk once enough unprocessed
            // content has accumulated, unless the content already processed or being processed ahead of the position
            // is running out (then even a short gap is taken, so playback does not catch up with it).
            // Live: one range covers about one live segment. Short ranges keep the time until new content is ready low
            // and let the parallel workers split the arrived audio between them; a freshly arrived segment (which may
            // be a little shorter than the chunk) is handed out at once instead of waiting for the next one.
            val liveChunk = if (live) minOf(chunkMs, LIVE_CHUNK_MS) else chunkMs
            val minGap = if (live) minOf(liveChunk, LIVE_MIN_GAP_MS) else liveChunk
            val coveredAhead = gap.first - positionMs
            val urgent = coveredAhead < liveChunk + (if (live) 1_500L else 0L)
            if (gap.second - gap.first < minGap && !urgent) return null
            val end = minOf(gap.second, addCap(gap.first, if (live) liveChunk else chunkMs, lim))
            val r = Range(gap.first, end)
            if (r.endMs <= r.startMs) return null
            inFlight.add(r)
            return r
        }
    }

    /**
     * Marks [range] processed and adds its cues. [actualEndMs] is the end the worker really processed: a worker that
     * reached the requested end in the middle of a sentence continues until that sentence ends, and the extended part
     * counts as processed too. The extended range owns the whole sentence; a parallel range that started at the
     * requested end and recognized the same sentence only from the middle (its first cue starts in the extension)
     * drops that fragment — whichever of the two completes first.
     */
    @Synchronized
    fun complete(range: Range, newCues: List<CastCue>, actualEndMs: Long = range.endMs) {
        inFlight.remove(range)
        val end = maxOf(range.endMs, actualEndMs)
        if (end > range.startMs) addProcessed(Range(range.startMs, end))
        // an earlier range that was extended into this one already owns the sentence this range began in
        val earlier = completed.filter { o -> o.startMs < range.startMs && o.endMs > range.startMs }
            .maxByOrNull { it.endMs }
        val own = ArrayList<CastCue>()
        for (c in newCues) {
            if (c.endMs <= c.startMs) continue
            if (earlier != null && c.startMs < earlier.endMs) continue
            own.add(c)
        }
        // this range was extended into a later range: cues the later range already added for the extension are its
        // fragment of the sentence completed here
        if (end > range.endMs) {
            cues.removeAll { e -> e.startMs >= range.endMs && e.startMs < end }
        }
        addCues(own)
        completed.add(Range(range.startMs, end))
        if (completed.size > 400) completed.subList(0, completed.size - 400).clear()
        // ... but `completed` is in completion order; keep the newest 400 entries only
        maybeClearGate()
    }

    private fun addCues(newCues: List<CastCue>) {
        for (c in newCues) {
            if (c.endMs <= c.startMs) continue
            val dup = cues.any { e ->
                (e.startMs == c.startMs && e.source == c.source && e.text == c.text) ||
                    (e.source == c.source && e.text == c.text && kotlin.math.abs(e.startMs - c.startMs) < 800L)
            }
            if (!dup) {
                // a new translation of the same moment replaces the old line (same start, different text)
                val same = cues.firstOrNull { e -> kotlin.math.abs(e.startMs - c.startMs) < 300L && !e.text.equals(c.text, true) }
                if (same != null && same.source == c.source) cues.remove(same)
                cues.add(c)
            }
        }
        cues.sortWith(compareBy<CastCue> { it.startMs }.thenBy { it.endMs })
    }

    /** [range] was cancelled before finishing: nothing was processed. */
    @Synchronized
    fun abort(range: Range) {
        inFlight.remove(range)
    }

    @Synchronized
    fun processedRanges(): List<Range> = processed.toList()

    @Synchronized
    fun cueSnapshot(): List<CastCue> = cues.toList()

    /**
     * The lines on screen at [posMs]: the last [maxLines] cues that have already started (startMs <= posMs), oldest
     * first, so each sentence is its own line and the last line is the sentence being spoken now. A cue whose start
     * time has not arrived yet is never shown (subtitles are generated ahead of playback); when several cues overlap
     * the newest one is the last line.
     */
    @Synchronized
    fun visibleCues(posMs: Long, maxLines: Int): List<CastCue> {
        if (maxLines <= 0) return emptyList()
        val started = cues.filter { it.startMs <= posMs }
        if (started.isEmpty()) return emptyList()
        return if (started.size > maxLines) started.subList(started.size - maxLines, started.size).toList() else started
    }

    /** The recognized texts of the last [n] cues that start before [posMs] (oldest first), for translation context. */
    @Synchronized
    fun sourcesBefore(posMs: Long, n: Int): List<String> {
        if (n <= 0) return emptyList()
        val before = cues.filter { it.startMs < posMs && it.source.isNotEmpty() }
        return if (before.size > n) before.subList(before.size - n, before.size).map { it.source } else before.map { it.source }
    }

    /**
     * How much processed content a live continuation gate needs from its position to clear: enough to keep playing
     * until the ahead processing catches up (half the preprocessing window, at least 3 s).
     */
    private fun continuationNeedMs(): Long = maxOf(3_000L, effPreprocess() / 2)

    /**
     * Clears the gate once its window is processed. The window is checked in pieces by [nextRange], so a gate may
     * open on a range whose end is not reached yet (e.g. a live continuation gate that gets more content while it
     * processes): only when nothing in the window is left unprocessed does it clear.
     */
    private fun maybeClearGate() {
        val g = gateStartMs ?: return
        val lim = limit()
        val rawEnd = addCap(g, gateWindowMs(g), Long.MAX_VALUE)
        if (live) {
            if (gatePartial) {
                if (liveEdgeMs <= g) return
                // a continuation gate only needs enough processed content from the position to keep playing;
                // the ahead processing takes it from there
                val enough = addCap(g, minOf(rawEnd - g, continuationNeedMs()), Long.MAX_VALUE)
                val end = minOf(enough, liveEdgeMs)
                if (firstUnprocessed(g, end) == null) { gateStartMs = null; gatePartial = false }
                return
            }
            if (liveEdgeMs < rawEnd) return
            if (firstUnprocessed(g, rawEnd) == null) { gateStartMs = null; gatePartial = false }
            return
        }
        val end = if (lim == Long.MAX_VALUE) rawEnd else minOf(rawEnd, lim)
        if (end <= g || firstUnprocessed(g, end) == null) { gateStartMs = null; gatePartial = false }
    }

    private fun addProcessed(r: Range) {
        processed.add(r)
        processed.sortBy { it.startMs }
        val merged = ArrayList<Range>(processed.size)
        for (x in processed) {
            val last = merged.lastOrNull()
            if (last != null && x.startMs <= last.endMs) {
                if (x.endMs > last.endMs) merged[merged.size - 1] = Range(last.startMs, x.endMs)
            } else merged.add(x)
        }
        processed.clear()
        processed.addAll(merged)
    }

    /** First sub-range of [from, to) not covered by [processed]; null when all of it is covered. */
    private fun firstUnprocessed(from: Long, to: Long): Pair<Long, Long>? =
        unprocessedGaps(from, to, processed).firstOrNull()

    /** First sub-range of [from, to) neither processed nor in flight (what a worker may still be given). */
    private fun firstUncovered(from: Long, to: Long): Pair<Long, Long>? {
        val claimed = ArrayList<Range>(processed.size + inFlight.size)
        claimed.addAll(processed); claimed.addAll(inFlight)
        claimed.sortBy { it.startMs }
        return unprocessedGaps(from, to, claimed).firstOrNull()
    }

    /** The sub-ranges of [from, to) not covered by [ranges] (sorted, non-overlapping), in order. */
    private fun unprocessedGaps(from: Long, to: Long, ranges: List<Range>): List<Pair<Long, Long>> {
        val out = ArrayList<Pair<Long, Long>>()
        if (to <= from) return out
        var cursor = from
        for (r in ranges) {
            if (r.endMs <= cursor) continue
            if (r.startMs >= to) break
            if (r.startMs > cursor) out.add(cursor to minOf(r.startMs, to))
            cursor = maxOf(cursor, r.endMs)
            if (cursor >= to) break
        }
        if (cursor < to) out.add(cursor to to)
        return out
    }

    companion object {
        /** how far ahead of the playback position subtitles are preprocessed at most */
        const val DEFAULT_AHEAD_MS = 120_000L
        /** 提前预处理（并缓存）多少秒：30 秒 – 10 分钟 */
        const val MIN_AHEAD_SEC = 30
        const val MAX_AHEAD_SEC = 600
        /** live: how much of the live window is kept as safety margin behind the live edge */
        const val LIVE_WINDOW_MARGIN_MS = 1_500L
        /**
         * how much audio one ahead processing task covers (a sentence is cut at its end). Short chunks keep the
         * latency until new content is ready low, so the workers stay ahead of playback even right after the first
         * preprocessing window.
         */
        const val DEFAULT_CHUNK_MS = 10_000L
        /** live: how much audio one ahead range covers at most (about one live HLS segment) */
        const val LIVE_CHUNK_MS = 4_000L
        /** live: a segment shorter than the chunk is still handed out once it has arrived (do not wait for the next) */
        private const val LIVE_MIN_GAP_MS = 3_000L
        const val MIN_PREPROCESS_SEC = 8
        const val MAX_PREPROCESS_SEC = 60
        /** 并行处理数: how many ranges may be processed at the same time */
        const val MIN_PARALLEL = 1
        const val MAX_PARALLEL = 4
        /** a gate window shared by parallel workers is not cut into pieces shorter than this */
        private const val MIN_GATE_CHUNK_MS = 4_000L
    }
}
