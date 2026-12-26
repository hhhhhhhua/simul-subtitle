package io.github.korenkrita.simulsub

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.media3.common.util.UnstableApi
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * The subtitle preprocessor of one cast: [CastSubtitlePlanner.maxParallel] worker threads take ranges from
 * [planner] (the preprocess window first, then up to 120 s ahead), decode the audio, run VAD + ASR + translation
 * and hand timed [CastCue]s back to the planner. A worker that reaches the end of its range in the middle of a
 * sentence keeps decoding past the range end until the sentence finishes, so no sentence is split at a chunk
 * boundary; the planner merges the results of the parallel ranges and removes duplicates. Everything is driven by
 * [CastSubtitlePlanner]: playback is gated by it, so video that is played has always been processed.
 */
@UnstableApi
class CastSubtitles(
    private val context: Context,
    private val source: CastSource,
    private val planner: CastSubtitlePlanner,
    private val prefs: Prefs,
    /** Called on the main thread whenever processed ranges, cues or the gate changed. */
    private val onChanged: () -> Unit,
    private val log: (String) -> Unit = {},
) {
    @Volatile private var stopped = false
    /** Bumped by [preempt]: work of an older generation is thrown away. */
    @Volatile private var gen = 0
    private val main = Handler(Looper.getMainLooper())
    private val decoders = CopyOnWriteArrayList<CastAudioDecoder>()
    private val translators = ArrayList<ByokTranslator>()
    private val lock = Any()
    /** One sherpa-onnx recognizer is shared by all workers; its decode is not thread-safe, so recognition calls are
     * serialized (decoding and translation still run in parallel per worker). */
    private val asrLock = Any()
    private val workers = CopyOnWriteArrayList<Thread>()
    private var coordinator: Thread? = null

    @Volatile var status: String? = null; private set

    /** A failed range is not retried forever: after this many failures in a row its subtitles are skipped. */
    private val decodeFailures = AtomicInteger(0)

    fun start() {
        coordinator = Thread({ runCoordinator() }, "jpsub-cast-subtitles").apply { isDaemon = true; start() }
    }

    /** Stops the engine; a range in progress is cancelled and not marked processed. */
    fun stop() {
        stopped = true
        preempt()
        runCatching { coordinator?.interrupt() }
        for (t in workers) runCatching { t.interrupt() }
    }

    /**
     * Drops the ranges being processed (a seek opened a gate that needs the workers now). The ranges are aborted, not
     * completed: they are processed again later if they are still needed.
     */
    fun preempt() {
        synchronized(lock) {
            gen++
            for (t in translators) runCatching { t.cancel() }
            translators.clear()
        }
        for (d in decoders) runCatching { d.cancelWork() }
    }

    private fun notifyChanged() {
        if (!stopped) main.post { onChanged() }
    }

    private fun runCoordinator() {
        var probe: ByokTranslator? = null
        var probeThread: Thread? = null
        var models: SherpaModels? = null
        try {
            val lang = prefs.sourceLang
            val target = prefs.targetLang
            val model = AsrModels.picked(lang, prefs.asrModel(lang))
            val asrId = model?.id ?: "ja-en"
            SherpaModels.filesRoot = context.filesDir
            val sm = runCatching { SherpaModels(context.assets, if (model?.finalOnly != null) 6 else 4) }.getOrNull()
            models = sm
            val asr = sm?.asr(asrId)
            if (asr == null) {
                status = when {
                    model?.builtIn == true -> "缺少内置语音识别模型「${model.name}」，投屏视频不显示字幕"
                    else -> "语音识别模型「${model?.name ?: asrId}」还没下载，投屏视频不显示字幕"
                }
                log("cast preprocess: asr unavailable ($asrId)")
                runWithoutAsr()
                return
            }
            status = null
            // The translator: BYOK when configured; without one (or with 不使用 LLM) the recognized text itself is
            // shown. A service never probed for its thinking-off switch is probed in the background while the first
            // audio is processed.
            val noLlm = prefs.noLlm
            val svc: ByokService? = if (noLlm) null else savedTranslator(prefs)
            if (noLlm) log("cast preprocess: no LLM (ASR text shown directly)")
            // computed even without a service now: the 不使用 LLM switch may be turned off while a cast runs
            val byokSystem = byokSystem(prefs.scene, lang, target)
            val variantName = AtomicReference<String?>(null)
            if (svc != null) {
                val stored = prefs.byokVariant(svc.url, svc.model)
                if (stored == null) {
                    val p = ByokTranslator(svc, byokSystem, null, deadlineMs = 6_000, maxTokens = mtMaxTokens(target))
                    probe = p
                    probeThread = Thread({
                        val steps = mutableListOf<ByokTranslator.Step>()
                        val variant = p.probe(steps)
                        val none = variant == null && p.exhausted(steps)
                        if (variant != null) {
                            variantName.set(variant.name)
                            prefs.setByokVariant(svc.url, svc.model, variant.name)
                        } else if (none) {
                            variantName.set(ByokTranslator.NONE_WORKED)
                            prefs.setByokVariant(svc.url, svc.model, ByokTranslator.NONE_WORKED)
                        }
                    }, "jpsub-cast-probe").apply { isDaemon = true; start() }
                } else variantName.set(stored)
            }
            val contextN = if (prefs.contextOn) prefs.contextSentences.coerceIn(0, Pipeline.MAX_PREVIOUS_SENTENCES) else 0

            val n = planner.maxParallel.coerceIn(CastSubtitlePlanner.MIN_PARALLEL, CastSubtitlePlanner.MAX_PARALLEL)
            val threads = ArrayList<Thread>(n)
            for (i in 0 until n) {
                val t = Thread({
                    runWorker(lang, target, asr, svc, byokSystem, variantName, probeThread, contextN)
                }, "jpsub-cast-sub-${i + 1}").apply { isDaemon = true }
                threads += t
                workers += t
            }
            if (stopped) return
            threads.forEach { it.start() }
            log("cast preprocess: ${threads.size} worker(s)")
            // keep the planner's live edge current while the workers are busy decoding
            var lastEdge = -1L
            while (!stopped) {
                if (source.live) {
                    val e = source.edgeMs()
                    if (e != lastEdge) {
                        lastEdge = e
                        planner.updateLiveEdge(e)
                        notifyChanged()
                    }
                }
                if (threads.none { it.isAlive }) break
                sleepQuiet(100)
            }
            // wait for the workers to leave sherpa-onnx before the recognizer is freed: a worker still inside
            // OfflineRecognizer.decode() would lock a destroyed mutex and abort the process (FORTIFY SIGABRT)
            for (t in threads) {
                while (t.isAlive) runCatching { t.join(200) }
            }
        } catch (t: Throwable) {
            if (!stopped) log("cast preprocess: coordinator failed ${t.javaClass.simpleName}: ${t.message}")
        } finally {
            synchronized(lock) {
                for (t in translators) runCatching { t.cancel() }
                translators.clear()
            }
            runCatching { probe?.cancel() }
            runCatching { models?.release() }
        }
    }

    private fun runWorker(
        lang: Lang?,
        target: Target,
        asr: Asr,
        svc: ByokService?,
        byokSystem: String,
        variantName: AtomicReference<String?>,
        probeThread: Thread?,
        contextN: Int,
    ) {
        // its own OkHttp client: preempt() cancels this worker's downloads without touching the other workers'
        val decoder = CastAudioDecoder(context, LanHttp.client(60), log).also { decoders.add(it) }
        var vad: SileroProb? = null
        try {
            vad = runCatching { SileroProb(context.assets) }.getOrNull()
            if (vad == null) {
                log("cast preprocess: VAD unavailable")
                return
            }
            while (!stopped) {
                val range = planner.nextRange()
                if (range == null) {
                    if (sleepQuiet(70)) break
                    continue
                }
                val myGen = gen
                val cancelled = { stopped || gen != myGen }
                log("cast preprocess: range ${range.startMs}-${range.endMs} (${if (source.live) "live edge ${source.edgeMs()}" else "vod"} par=${planner.maxParallel})")
                var translator: ByokTranslator? = null
                val translatorNow: () -> ByokTranslator? = {
                    translator?.let { it }
                        ?: run {
                            // 不使用 LLM (read live): no translator; turned off mid-cast, use the saved service if any
                            val s = if (prefs.noLlm) null else svc ?: savedTranslator(prefs)
                            val t = s?.let {
                                openTranslator(it, byokSystem, variantName, probeThread, target, myGen, cancelled)
                            }
                            if (t != null) translator = t
                            t
                        }
                }
                val outcome = try {
                    processRange(range, lang, asr, vad, contextN, actualEndCap(range), cancelled, decoder, translatorNow)
                } catch (t: Throwable) {
                    if (!cancelled()) log("cast preprocess: range failed ${t.javaClass.simpleName}: ${t.message}")
                    null
                } finally {
                    translator?.let { t ->
                        synchronized(lock) { translators.remove(t) }
                        runCatching { t.cancel() }
                    }
                }
                if (stopped) { planner.abort(range); break }
                if (gen != myGen) { planner.abort(range); continue }
                if (planner.bypass()) { planner.abort(range); continue } // 预处理关闭：丢弃结果
                if (outcome == null) {
                    val fails = decodeFailures.incrementAndGet()
                    log("cast preprocess: no audio decoded for ${range.startMs}-${range.endMs} (failures=$fails)")
                    if (fails >= 2) {
                        // undecodable media must not block playback forever: skip its subtitles
                        planner.complete(range, emptyList())
                        notifyChanged()
                    } else planner.abort(range)
                    continue
                }
                decodeFailures.set(0)
                val ext = if (outcome.actualEndMs > range.endMs) " ext=${outcome.actualEndMs}" else ""
                log("cast preprocess: done ${range.startMs}-${range.endMs}$ext cues=${outcome.cues.size}")
                planner.complete(range, outcome.cues, outcome.actualEndMs)
                notifyChanged()
            }
        } catch (t: Throwable) {
            if (!stopped) log("cast preprocess: worker failed ${t.javaClass.simpleName}: ${t.message}")
        } finally {
            decoders.remove(decoder)
            runCatching { vad?.release() }
        }
    }

    /** The furthest end a range may be extended to (to finish its last sentence). */
    private fun actualEndCap(range: CastSubtitlePlanner.Range): Long {
        val want = if (range.endMs > Long.MAX_VALUE - EXT_MAX_MS) Long.MAX_VALUE else range.endMs + EXT_MAX_MS
        // live: the rest of the sentence is still arriving; the extension loop only takes audio already arrived
        if (source.live) return want
        val lim = planner.limitMs()
        return if (lim == Long.MAX_VALUE) want else minOf(want, lim)
    }

    private fun openTranslator(
        svc: ByokService,
        byokSystem: String,
        variantName: AtomicReference<String?>,
        probeThread: Thread?,
        target: Target,
        myGen: Int,
        cancelled: () -> Boolean,
    ): ByokTranslator? {
        probeThread?.let { t -> if (t.isAlive) runCatching { t.join(2_000) } }
        if (cancelled()) return null
        val name = variantName.get()
        val variant = if (name == null || name == ByokTranslator.NONE_WORKED) null else ByokTranslator.variant(name)
        val t = ByokTranslator(svc, byokSystem, variant, deadlineMs = 15_000, maxTokens = mtMaxTokens(target))
        synchronized(lock) {
            if (stopped || gen != myGen) { runCatching { t.cancel() }; return null }
            translators.add(t)
        }
        return t
    }

    /** Without a recognition model: wait for the live edge / decode nothing and mark ranges processed (no subtitles). */
    private fun runWithoutAsr() {
        var lastEdge = -1L
        while (!stopped) {
            if (planner.bypass()) { if (sleepQuiet(120)) break; continue }
            if (source.live) {
                val e = source.edgeMs()
                if (e != lastEdge) { lastEdge = e; planner.updateLiveEdge(e); notifyChanged() }
            }
            val r = planner.nextRange()
            if (r == null) { if (sleepQuiet(120)) break; continue }
            planner.complete(r, emptyList())
            notifyChanged()
        }
    }

    /** The saved BYOK service when it is complete enough to translate with; null: none (the recognized text is shown). */
    private fun savedTranslator(p: Prefs): ByokService? =
        p.byokService()?.takeIf { it.model.isNotEmpty() && ByokTranslator.chatUrl(it.url).second != null }

    private fun sleepQuiet(ms: Long): Boolean = try {
        Thread.sleep(ms); false
    } catch (_: InterruptedException) {
        true
    }

    private class Outcome(val cues: List<CastCue>, val actualEndMs: Long)
    private class Raw(val startMs: Long, val endMs: Long, val source: String, val text: String)

    private fun mediaFor(
        startMs: Long,
        endMs: Long,
        cancelled: () -> Boolean,
        onEdge: (Long) -> Unit,
    ): CastMediaSource? = when (source) {
        is CastProgressiveSource -> CastMediaSource.Progressive(source.uri)
        is CastVodHlsSource -> CastMediaSource.Hls(source.segmentsFor(startMs, endMs, cancelled) {})
        is CastLiveHlsSource -> source.segmentsFor(startMs, endMs, cancelled, onEdge)?.let { CastMediaSource.Hls(it) }
    }

    /**
     * Processes [range]: decode its audio to 16 kHz mono, cut sentences with the VAD + [Segmenter], recognize and
     * translate them, and return timed cues. When the range ends in the middle of a sentence, more audio is decoded
     * (up to [EXT_MAX_MS] past the range end) until the sentence finishes; the returned actual end covers that
     * extension. Null when the audio could not be decoded (cancellation is checked by the caller through cancelled()).
     */
    private fun processRange(
        range: CastSubtitlePlanner.Range,
        lang: Lang?,
        asr: Asr,
        vad: SileroProb,
        contextN: Int,
        maxEnd: Long,
        cancelled: () -> Boolean,
        decoder: CastAudioDecoder,
        translator: () -> ByokTranslator?,
    ): Outcome? {
        val media = mediaFor(range.startMs, range.endMs, cancelled) { edge -> planner.updateLiveEdge(edge) }
        if (cancelled()) return null
        if (media == null) return null
        val pcm = decoder.decode(media, range.startMs, range.endMs) ?: return null
        if (cancelled()) return null

        // VAD + segmentation (finals only: no drafts are needed for pre-generated subtitles)
        val finals = ArrayList<AsrJob>()
        // the utterance open at the range end, if any: the extension follows exactly this one until it finishes
        var openId = -1L
        var followedDone = false
        val seg = Segmenter({ job ->
            if (job.isFinal) {
                finals.add(job)
                if (openId >= 0L && job.segmentId == openId) followedDone = true
            }
        },
            minFinalMs = 400, maxHoldSilenceMs = 1_500, maxUtteranceMs = 7_000,
            draftEveryMs = 1_000_000, earlyCutAfterMs = 3_000, earlyCutSilenceMs = 192)
        val frameSize = seg.frameSize
        val frame = FloatArray(frameSize)
        val frameMs = frameSize * 1000 / 16_000

        /** Feeds [samples] (starting at timeline [fromMs]); returns false when it stopped early (cancelled / done). */
        fun feed(samples: FloatArray, fromMs: Long, stopOnFollowed: Boolean): Boolean {
            var off = 0
            var idx = 0
            while (off < samples.size) {
                if (cancelled()) return false
                val n = minOf(frameSize, samples.size - off)
                System.arraycopy(samples, off, frame, 0, n)
                if (n < frameSize) java.util.Arrays.fill(frame, n, frameSize, 0f)
                off += frameSize
                idx++
                val prob = vad.prob(frame)
                seg.accept(frame.copyOf(), prob, fromMs + idx.toLong() * frameMs, estimated = false)
                if (stopOnFollowed && followedDone) return false
            }
            return true
        }

        if (!feed(pcm, range.startMs, stopOnFollowed = false)) return null
        if (seg.inUtterance) openId = seg.openSegmentId

        // The range ended in the middle of a sentence: keep decoding (and waiting for the live stream to arrive) until
        // that sentence finishes, so the split does not break it. The extension belongs to this range up to the end
        // of the sentence; audio after it is left for the next range.
        var actualEnd = range.endMs
        var curEnd = range.endMs
        val hardMaxEnd = minOf(maxEnd, range.endMs + EXT_MAX_MS)
        while (openId >= 0L && !followedDone && !cancelled()) {
            if (curEnd >= hardMaxEnd) break
            var sliceEnd = minOf(curEnd + EXT_STEP_MS, hardMaxEnd)
            if (source.live) {
                // live: only settle a sentence with audio that has already arrived. Do not wait at the live edge for
                // the rest of it: the range must finish quickly so the next one can start; the rest of the sentence
                // is processed by the next range as soon as it arrives.
                if (planner.limitMs() < sliceEnd) break
            } else {
                val lim = planner.limitMs()
                if (lim != Long.MAX_VALUE) sliceEnd = minOf(sliceEnd, lim)
            }
            if (sliceEnd <= curEnd) break
            val more = mediaFor(curEnd, sliceEnd, cancelled) { edge -> planner.updateLiveEdge(edge) }
            if (cancelled()) return null
            if (more == null) break
            val pcm2 = decoder.decode(more, curEnd, sliceEnd)
            if (cancelled()) return null
            if (pcm2 == null) {
                log("cast preprocess: extension decode failed ${curEnd}-${sliceEnd}")
                break
            }
            feed(pcm2, curEnd, stopOnFollowed = true)
            if (followedDone) {
                val done = finals.lastOrNull { it.segmentId == openId }
                actualEnd = minOf(sliceEnd, maxOf(range.endMs, done?.audioEndAt ?: sliceEnd))
                curEnd = actualEnd
                break
            }
            curEnd = sliceEnd
            actualEnd = sliceEnd
        }
        // flush what is still open: an utterance that started before the end of the extension but did not finish is
        // cut there (it continues in the next range); none of its audio is used if the next range starts at curEnd
        if (seg.inUtterance && !(followedDone && seg.openSegmentId == openId)) seg.flush()
        if (cancelled()) return null
        // drop a final that lies entirely in audio beyond actualEnd (e.g. the forced-cut tail of the followed
        // utterance's successor, produced only because the slice went a little past the sentence end)
        val usable = finals.filter { it.audioEndAt <= maxOf(actualEnd, range.endMs) + 1 }
        // translation context: the sentences before this range (from the planner) plus the ones of this range
        val baseCtx: List<String> = if (contextN > 0) planner.sourcesBefore(range.startMs, contextN) else emptyList()
        val localCtx = ArrayDeque<String>()
        val raw = ArrayList<Raw>()
        val jobs = if (actualEnd > range.endMs) usable else finals
        for (job in jobs) {
            if (cancelled()) return null
            val endMsJob = job.audioEndAt
            val startMsJob = (endMsJob - job.samples.size / 16L).coerceAtLeast(range.startMs)
            val text0 = runCatching { synchronized(asrLock) { asr.recognize(job.samples) } }.getOrNull() ?: continue
            val cleaned = Hallucinations.clean(text0, null)
            val shown = when (lang) {
                Lang.EN -> Recognition.englishOnly(cleaned)
                Lang.JA -> Recognition.japaneseOnly(cleaned)
                else -> cleaned
            }
            val src = shown?.text?.trim().orEmpty()
            if (src.isEmpty() || src.none { it.isLetterOrDigit() }) continue
            // 不使用 LLM (read live): the recognized text is the subtitle itself, no translator request
            val mt = if (prefs.noLlm) null else translator()
            if (cancelled()) return null
            var text = src
            if (mt != null) {
                val ctx = if (contextN > 0) {
                    val l = ArrayList<String>(contextN)
                    l.addAll(baseCtx)
                    l.addAll(localCtx)
                    l.takeLast(contextN)
                } else emptyList()
                val r = runCatching { mt.translate(byokUser(src, emptyList(), ctx)) }.getOrNull()
                if (cancelled()) return null
                if (r != null && r.usable) text = r.text
                else log("cast preprocess: translate failed (${r?.http} ${r?.error})")
            }
            if (contextN > 0) {
                localCtx.addLast(src)
                while (localCtx.size > contextN) localCtx.removeFirst()
            }
            raw.add(Raw(
                startMsJob.coerceIn(range.startMs, actualEnd),
                endMsJob.coerceIn(range.startMs, actualEnd),
                src, text,
            ))
        }
        raw.sortBy { it.startMs }
        val cues = ArrayList<CastCue>(raw.size)
        for (i in raw.indices) {
            val c = raw[i]
            val next = raw.getOrNull(i + 1)?.startMs
            val natural = c.startMs + (900L + c.text.length * 70L).coerceIn(1_800L, 8_000L)
            var end = if (next != null) minOf(natural, next) else natural
            end = minOf(end, actualEnd)
            if (end <= c.startMs) end = minOf(actualEnd, c.startMs + 300)
            if (end > c.startMs) cues.add(CastCue(c.startMs, end, c.source, c.text))
        }
        return Outcome(cues, actualEnd)
    }

    private companion object {
        /** how far past the end of a range the last sentence is followed to its end */
        const val EXT_MAX_MS = 8_000L
        /** extension decoding step (1.024 s = a whole number of 32 ms frames) */
        const val EXT_STEP_MS = 1_024L
    }
}
