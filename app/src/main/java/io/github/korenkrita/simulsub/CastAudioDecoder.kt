package io.github.korenkrita.simulsub

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaFormat
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.FileDataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.MediaExtractorCompat
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.ts.TsExtractor
import okhttp3.OkHttpClient
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.floor
import kotlin.math.roundToInt

/** One HLS segment on the cast timeline (milliseconds). */
class CastSegment(
    val url: String,
    val initUrl: String?,
    val initByteRangeOffset: Long,
    val initByteRangeLength: Long,
    val byteRangeOffset: Long,
    val byteRangeLength: Long,
    val startMs: Long,
    val endMs: Long,
    /** AES-128 / DRM: not decodable here */
    val encrypted: Boolean,
)

/** The media a cast is playing, as far as the subtitle preprocessor needs it. */
sealed class CastMediaSource {
    /** A progressive / local file, decoded with [MediaExtractorCompat]. */
    class Progressive(val uri: String) : CastMediaSource()
    /** HLS segments in cast timeline order. */
    class Hls(val segments: List<CastSegment>) : CastMediaSource()
}

/** 16 kHz mono PCM decoded from one decoder output buffer, starting at [ptsUs] (the decoder's timeline). */
private class PcmChunk(val ptsUs: Long, val samples: FloatArray)

/**
 * Decodes audio from a progressive source or HLS segments into 16 kHz mono floats for a timeline range.
 * All work is blocking and runs on the subtitle worker thread.
 */
@UnstableApi
class CastAudioDecoder(
    private val context: Context,
    private val http: OkHttpClient,
    private val log: (String) -> Unit = {},
) {
    /** Cancels the current work (seek / stop); [decode] returns null. Not terminal: later calls work. */
    @Volatile private var epoch = 0
    private val scope = CastMediaCache.CancelScope(http)
    /** Media reads go through the shared disk cache (read-only: [CastPrefetcher] is the only writer). */
    private val cacheFactory: CacheDataSource.Factory =
        CastMediaCache.readerDataSourceFactory(context, scope)
    private val initCache = HashMap<String, ByteArray>()

    fun cancelWork() {
        epoch++
        scope.cancel()
    }

    /**
     * Decodes [startMs, endMs) of the cast timeline into 16 kHz mono floats, exactly (endMs - startMs) * 16 samples
     * (silence where there is no audio). Null when the source cannot be decoded (or the work was cancelled).
     */
    fun decode(src: CastMediaSource, startMs: Long, endMs: Long): FloatArray? {
        val e = epoch
        val total = ((endMs - startMs) * 16).coerceAtLeast(0)
        if (total <= 0) return FloatArray(0)
        if (total > 16_000L * 600) return null // sanity: a single range is never longer than 10 minutes
        val out = FloatArray(total.toInt())
        return when (src) {
            is CastMediaSource.Progressive -> decodeProgressive(src.uri, startMs, endMs, out, e)
            is CastMediaSource.Hls -> decodeHls(src, startMs, endMs, out, e)
        }
    }

    private fun decodeProgressive(uri: String, startMs: Long, endMs: Long, out: FloatArray, e: Int): FloatArray? {
        val factory: androidx.media3.datasource.DataSource.Factory =
            if (uri.startsWith("file:")) DefaultDataSource.Factory(context, OkHttpDataSource.Factory(http))
            else cacheFactory
        val extractor = try {
            MediaExtractorCompat(DefaultExtractorsFactory(), factory).apply { setDataSource(uri) }
        } catch (t: Throwable) {
            log("cast decode: open failed ${t.javaClass.simpleName}: ${t.message}")
            return null
        }
        try {
            val track = pickAudioTrack(extractor) ?: run { log("cast decode: no audio track"); return null }
            val tf = extractor.getTrackFormat(track)
            log("cast decode: track $track mime=${tf.getString("mime")} sr=${tf.getInteger(MediaFormat.KEY_SAMPLE_RATE, -1)} ch=${tf.getInteger(MediaFormat.KEY_CHANNEL_COUNT, -1)}")
            extractor.selectTrack(track)
            if (startMs > 0) runCatching { extractor.seekTo(startMs * 1000, MediaExtractorCompat.SEEK_TO_PREVIOUS_SYNC) }
            val endUs = if (endMs > 0) endMs * 1000 + 500_000 else Long.MAX_VALUE
            val chunks = decodePcm(extractor, track, endUs, e) ?: return null
            if (epoch != e) return null
            for (c in chunks) place(out, startMs, c.ptsUs / 1000.0, c.samples)
            return out
        } catch (t: Throwable) {
            if (epoch == e) log("cast decode: progressive failed ${t.javaClass.simpleName}: ${t.message}")
            return null
        } finally {
            runCatching { extractor.release() }
        }
    }

    private fun decodeHls(src: CastMediaSource.Hls, startMs: Long, endMs: Long, out: FloatArray, e: Int): FloatArray? {
        var any = false
        for (seg in src.segments) {
            if (epoch != e) return null
            if (seg.endMs <= startMs || seg.startMs >= endMs) continue
            if (seg.encrypted) {
                log("cast decode: encrypted HLS segment skipped")
                continue
            }
            val bytes = try {
                val init = if (seg.initUrl != null) initBytes(seg, e) else null
                val media = download(seg.url, seg.byteRangeOffset, seg.byteRangeLength, e) ?: continue
                if (init != null) init + media else media
            } catch (t: Throwable) {
                if (epoch != e) return null
                log("cast decode: segment download failed ${t.javaClass.simpleName}: ${t.message}")
                continue
            }
            val tmp = File(context.cacheDir, "cast-seg-${Thread.currentThread().id}.bin")
            val chunks = try {
                tmp.writeBytes(bytes)
                val factory = DefaultDataSource.Factory(context, FileDataSource.Factory())
                val extractor = MediaExtractorCompat(DefaultExtractorsFactory().setTsExtractorMode(TsExtractor.MODE_HLS), factory)
                try {
                    extractor.setDataSource(tmp.toURI().toString())
                    val track = pickAudioTrack(extractor) ?: continue
                    extractor.selectTrack(track)
                    decodePcm(extractor, track, Long.MAX_VALUE, e)
                } finally {
                    runCatching { extractor.release() }
                }
            } catch (t: Throwable) {
                if (epoch == e) log("cast decode: segment decode failed ${t.javaClass.simpleName}: ${t.message}")
                null
            } finally {
                runCatching { tmp.delete() }
            }
            if (epoch != e) return null
            if (chunks.isNullOrEmpty()) continue
            any = true
            // a segment's first audio sample belongs to the segment's start on the timeline
            val p0 = chunks.first().ptsUs
            for (c in chunks) place(out, startMs, seg.startMs + (c.ptsUs - p0) / 1000.0, c.samples)
        }
        if (!any && src.segments.isNotEmpty()) log("cast decode: no audio decoded for HLS range")
        return if (epoch == e) out else null
    }

    private fun initBytes(seg: CastSegment, e: Int): ByteArray? {
        val url = seg.initUrl ?: return null
        val key = "$url|${seg.initByteRangeOffset}|${seg.initByteRangeLength}"
        synchronized(initCache) { initCache[key]?.let { return it } }
        val b = download(url, seg.initByteRangeOffset, seg.initByteRangeLength, e) ?: return null
        synchronized(initCache) { if (initCache.size < 64) initCache[key] = b }
        return b
    }

    private fun download(url: String, offset: Long, length: Long, e: Int): ByteArray? {
        if (epoch != e) return null
        if (url.startsWith("file:")) {
            val bytes = File(java.net.URI(url)).readBytes()
            return if (length >= 0) {
                val from = offset.toInt().coerceIn(0, bytes.size)
                val to = (offset + length).toInt().coerceIn(from, bytes.size)
                bytes.copyOfRange(from, to)
            } else bytes
        }
        // through the shared cache: a cached span is read from disk, a missing one is downloaded and stored
        val spec = DataSpec.Builder()
            .setUri(url)
            .setPosition(if (length >= 0 && offset > 0) offset else 0L)
            .setLength(if (length >= 0) length else -1L)
            .build()
        val ds = cacheFactory.createDataSource()
        try {
            ds.open(spec)
            val out = ByteArrayOutputStream()
            val buf = ByteArray(32 * 1024)
            while (true) {
                if (epoch != e) return null
                val n = ds.read(buf, 0, buf.size)
                if (n < 0) break
                out.write(buf, 0, n)
                if (out.size() > MAX_DOWNLOAD_BYTES) return null
            }
            return if (epoch == e) out.toByteArray() else null
        } catch (t: Throwable) {
            if (epoch == e) log("cast decode: download failed ${t.javaClass.simpleName}: ${t.message}")
            return null
        } finally {
            runCatching { ds.close() }
        }
    }

    private companion object {
        /** A single HLS segment / init segment is never this large; a runaway response is refused. */
        private const val MAX_DOWNLOAD_BYTES = 128 * 1024 * 1024
    }

    private fun pickAudioTrack(extractor: MediaExtractorCompat): Int? {
        for (i in 0 until extractor.getTrackCount()) {
            val f = extractor.getTrackFormat(i)
            val mime = f.getString("mime") ?: continue
            if (mime.startsWith("audio/")) return i
        }
        return null
    }

    /**
     * Decodes the selected audio track of [extractor] to 16 kHz mono chunks until end of input, [endUs], or cancel.
     * Returns null when the codec cannot be created or the work was cancelled.
     */
    private fun decodePcm(extractor: MediaExtractorCompat, track: Int, endUs: Long, e: Int): List<PcmChunk>? {
        val format = extractor.getTrackFormat(track)
        val mime = format.getString("mime") ?: return null
        val codec = try {
            MediaCodec.createDecoderByType(mime)
        } catch (t: Throwable) {
            log("cast decode: no decoder for $mime")
            return null
        }
        val chunks = ArrayList<PcmChunk>()
        try {
            codec.configure(format, null, null, 0)
            codec.start()
            val sampleBuf: ByteBuffer = ByteBuffer.allocateDirect(1 shl 20)
            var inputDone = false
            var outputDone = false
            val info = MediaCodec.BufferInfo()
            var outFormat: MediaFormat = codec.outputFormat
            var idleAfterInput = 0
            while (!outputDone && epoch == e) {
                if (!inputDone) {
                    val idx = codec.dequeueInputBuffer(10_000)
                    if (idx >= 0) {
                        val size = extractor.readSampleData(sampleBuf, 0)
                        if (size < 0) {
                            codec.queueInputBuffer(idx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            val t = extractor.getSampleTime()
                            if (t >= endUs) {
                                codec.queueInputBuffer(idx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            } else {
                                val ib = codec.getInputBuffer(idx)!!
                                ib.clear()
                                sampleBuf.position(0)
                                sampleBuf.limit(size)
                                ib.put(sampleBuf)
                                codec.queueInputBuffer(idx, 0, size, t, 0)
                                extractor.advance()
                            }
                        }
                    }
                }
                val oi = codec.dequeueOutputBuffer(info, if (inputDone) 10_000 else 0)
                when {
                    oi >= 0 -> {
                        if (info.size > 0) {
                            val ob = codec.getOutputBuffer(oi)?.duplicate()
                            if (ob != null) {
                                ob.order(ByteOrder.LITTLE_ENDIAN)
                                ob.position(info.offset)
                                ob.limit(info.offset + info.size)
                                val samples = to16kMono(ob, outFormat)
                                if (samples.isNotEmpty()) chunks.add(PcmChunk(info.presentationTimeUs, samples))
                            }
                        }
                        val eos = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        codec.releaseOutputBuffer(oi, false)
                        if (eos) outputDone = true
                        idleAfterInput = 0
                    }
                    oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> outFormat = codec.outputFormat
                    oi == MediaCodec.INFO_TRY_AGAIN_LATER -> if (inputDone) {
                        idleAfterInput++
                        if (idleAfterInput > 300) outputDone = true // 3 s with no output after EOS: give up
                    }
                }
            }
            if (epoch != e) return null
            return chunks
        } catch (t: Throwable) {
            if (epoch == e) log("cast decode: pcm failed ${t.javaClass.simpleName}: ${t.message}")
            return null
        } finally {
            runCatching { codec.stop() }
            runCatching { codec.release() }
        }
    }

    /** One decoded output buffer (source rate / channels / encoding) as 16 kHz mono floats. */
    private fun to16kMono(buf: ByteBuffer, format: MediaFormat): FloatArray {
        val sr = format.getInteger(MediaFormat.KEY_SAMPLE_RATE, 16_000).coerceAtLeast(1)
        val ch = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT, 1).coerceAtLeast(1)
        val enc = if (format.containsKey("pcm-encoding")) format.getInteger("pcm-encoding") else AudioFormat.ENCODING_PCM_16BIT
        val bytesPerSample = when (enc) {
            AudioFormat.ENCODING_PCM_8BIT -> 1
            AudioFormat.ENCODING_PCM_FLOAT, AudioFormat.ENCODING_PCM_32BIT -> 4
            else -> 2
        }
        val frameBytes = ch * bytesPerSample
        val frames = if (frameBytes > 0) buf.remaining() / frameBytes else 0
        if (frames <= 0) return FloatArray(0)
        val mono = FloatArray(frames)
        for (f in 0 until frames) {
            var sum = 0f
            for (c in 0 until ch) {
                sum += when (enc) {
                    AudioFormat.ENCODING_PCM_FLOAT -> buf.getFloat()
                    AudioFormat.ENCODING_PCM_8BIT -> ((buf.get().toInt() and 0xFF) - 128) / 128f
                    AudioFormat.ENCODING_PCM_32BIT -> buf.getInt() / 2147483648f
                    else -> buf.getShort() / 32768f
                }
            }
            mono[f] = sum / ch
        }
        if (sr == 16_000) return mono
        val outLen = ((frames.toLong() * 16_000 + sr - 1) / sr).toInt().coerceAtLeast(1)
        val out = FloatArray(outLen)
        val step = sr / 16_000.0
        for (j in 0 until outLen) {
            val pos = j * step
            if (pos >= frames) break
            val i0 = floor(pos).toInt()
            val i1 = (i0 + 1).coerceAtMost(frames - 1)
            val frac = (pos - i0).toFloat()
            out[j] = mono[i0] * (1f - frac) + mono[i1] * frac
        }
        return out
    }

    /** Copies 16 kHz [samples] (first sample at [timeFirstMs] on the cast timeline) into [out] for range start [rangeStartMs]. */
    private fun place(out: FloatArray, rangeStartMs: Long, timeFirstMs: Double, samples: FloatArray) {
        val base = ((timeFirstMs - rangeStartMs) * 16.0).roundToInt()
        for (j in samples.indices) {
            val idx = base + j
            if (idx < 0) continue
            if (idx >= out.size) break
            out[idx] = samples[j]
        }
    }
}
