package io.github.korenkrita.simulsub

import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig
import com.k2fsa.sherpa.onnx.OfflineTransducerModelConfig
import com.k2fsa.sherpa.onnx.OfflineWhisperModelConfig
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import java.io.File

/**
 * The speech models under [root], the same layout as in the phone's APK assets: one recognizer per spoken language
 * (asr/ja-en, asr/ja, asr/en), and vad/.
 */
class SherpaModels(root: File, threads: Int) {
    private val asr = mapOf(
        Lang.JA to SherpaAsr(recognizer(root, "asr/ja", threads, whisper = false), timed = true),
        Lang.EN to SherpaAsr(recognizer(root, "asr/en", threads, whisper = true), timed = false),
        // 不确定: ReazonSpeech's ja-en hears either language
        null to SherpaAsr(recognizer(root, "asr/ja-en", threads, whisper = false), timed = true),
    )
    fun asr(lang: Lang?): Asr? = asr[lang]
    fun release() = asr.values.forEach { it.release() }
}

/**
 * Japanese is SenseVoice, 不确定 ReazonSpeech ja-en (a transducer); English is Whisper base.en, which hears it far
 * better. ReazonSpeech's and SenseVoice's token times let the pipeline bring back words a longer recognition dropped;
 * Whisper's are all zero, so an English session is without that repair.
 */
private fun recognizer(root: File, dir: String, threads: Int, whisper: Boolean): OfflineRecognizer {
    val path = { name: String -> File(root, "$dir/$name").path }
    return if (dir == "asr/ja") OfflineRecognizer(OfflineRecognizerConfig.builder().setOfflineModelConfig(OfflineModelConfig.builder()
        .setSenseVoice(OfflineSenseVoiceModelConfig.builder().setModel(path("model.int8.onnx")).setLanguage("ja")
            .setInverseTextNormalization(false).build())
        .setTokens(path("tokens.txt")).setNumThreads(threads).setModelType("sense_voice").build()).build())
    else if (whisper) OfflineRecognizer(OfflineRecognizerConfig.builder().setOfflineModelConfig(OfflineModelConfig.builder()
        .setWhisper(OfflineWhisperModelConfig.builder().setEncoder(path("encoder.int8.onnx")).setDecoder(path("decoder.int8.onnx"))
            .setLanguage("en").setTask("transcribe").build())
        .setTokens(path("tokens.txt")).setNumThreads(threads).setModelType("whisper").build()).build())
    else OfflineRecognizer(OfflineRecognizerConfig.builder().setOfflineModelConfig(OfflineModelConfig.builder()
        .setTransducer(OfflineTransducerModelConfig.builder().setEncoder(path("encoder.int8.onnx"))
            .setDecoder(path(if (dir == "asr/ja-en") "decoder.onnx" else "decoder.int8.onnx")).setJoiner(path("joiner.int8.onnx")).build())
        .setTokens(path("tokens.txt")).setNumThreads(threads).setModelType("transducer").build())
        // modified_beam_search: a little more accurate for a third more time, which is a few percent of real time
        .setDecodingMethod("modified_beam_search").setMaxActivePaths(4).build())
}

/** [timed]: the model gives each token's time ([Recognition.of] reads them; Whisper's come all zero). */
class SherpaAsr(private val rec: OfflineRecognizer, private val timed: Boolean) : Asr {
    override fun recognize(samples: FloatArray): String = recognizeTimed(samples).text

    override fun recognizeTimed(samples: FloatArray): Recognition {
        val s = rec.createStream()
        try {
            s.acceptWaveform(Recognition.padded(samples), 16_000)
            rec.decode(s)
            val r = rec.getResult(s)
            return if (timed) Recognition.of(r.text, r.tokens, r.timestamps, Recognition.PAD_S) else Recognition(r.text, null)
        } finally { s.release() }
    }

    fun release() = rec.release()
}

/** Silero VAD for per-frame speech probability only; [Segmenter] cuts. */
class SileroProb(root: File) {
    private val vad = Vad(VadModelConfig.builder().setSileroVadModelConfig(SileroVadModelConfig.builder()
        .setModel(File(root, "vad/silero_vad.onnx").path).setWindowSize(512).build()).setSampleRate(16_000).setNumThreads(1).build())
    fun prob(frame: FloatArray): Float = vad.compute(frame)
    fun release() = vad.release()
}
