package io.github.korenkrita.simulsub

import android.content.res.AssetManager
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineParaformerModelConfig
import com.k2fsa.sherpa.onnx.OfflineQwen3AsrModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig
import com.k2fsa.sherpa.onnx.OfflineTransducerModelConfig
import com.k2fsa.sherpa.onnx.OfflineWhisperModelConfig
import com.k2fsa.sherpa.onnx.QnnConfig
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import java.io.File

/**
 * The models ship inside the APK (app/src/main/assets, put there by setup.sh), one per spoken language, and sherpa-onnx
 * reads them from the assets directly:
 *   models/asr/ja-en/  encoder.int8.onnx, decoder.onnx, joiner.int8.onnx, tokens.txt  (ReazonSpeech ja-en, 不确定)
 *   models/asr/ja/     model.int8.onnx, tokens.txt  (SenseVoice, Japanese)
 *   models/asr/en/     encoder.int8.onnx, decoder.int8.onnx, tokens.txt  (Whisper base.en)
 *   models/asr/zh/     model.int8.onnx, tokens.txt  (Paraformer, Chinese)
 *   models/asr/ko/     encoder.int8.onnx, decoder.int8.onnx, joiner.int8.onnx, tokens.txt  (Zipformer, Korean)
 * Other models of [AsrModels] are downloaded into the app's files (asr/[id]) and read from there.
 *   models/vad/silero_vad.onnx
 */
private const val ASR_DIR = "models/asr"
private const val VAD = "models/vad/silero_vad.onnx"

/**
 * The recognizers a session can use: the one picked for its spoken language (a built-in model from the APK's assets,
 * or one the user downloaded into the app's files), read from [assets] or from disk.
 */
class SherpaModels(private val assets: AssetManager, private val threads: Int) {
    /** The loaded models by [AsrModels] id; loaded on first use (the session thread), freed by [release]. */
    private val loaded = HashMap<String, SherpaAsr>()

    fun asr(id: String): Asr? {
        synchronized(loaded) { loaded[id]?.let { return it } }
        val m = AsrModels.byId(id) ?: return null
        // a download that is not there (or incomplete) must not reach sherpa-onnx, which would abort on the missing file
        if (!m.builtIn && !AsrModels.present(filesRoot, m)) return null
        val rec = runCatching { recognizer(m) }.getOrNull() ?: return null
        val asr = SherpaAsr(rec, timed = m.kind == AsrModels.Kind.TRANSDUCER || m.kind == AsrModels.Kind.SENSE_VOICE)
        synchronized(loaded) { return loaded.getOrPut(id) { asr } }
    }

    /** sherpa-onnx reads a built-in model from the APK's assets (by path), a downloaded one from its files on disk. */
    private fun recognizer(m: AsrModels.Model): OfflineRecognizer {
        val dir = AsrModels.modelDir(filesRoot, m).path
        val config = configOf(m, threads) { name -> "$dir/$name" }
        return if (m.builtIn) OfflineRecognizer(assets, config) else OfflineRecognizer(null, config)
    }

    fun release() = synchronized(loaded) { loaded.values.forEach { it.release() }; loaded.clear() }

    companion object {
        /** Where downloaded models go: the app's files directory, asr/[id] inside it. */
        lateinit var filesRoot: File

        /** The sherpa-onnx config of one model: a ReazonSpeech transducer, Whisper, SenseVoice, or Qwen3-ASR. */
        fun configOf(m: AsrModels.Model, threads: Int, dir: (String) -> String): OfflineRecognizerConfig = when (m.kind) {
            AsrModels.Kind.SENSE_VOICE -> OfflineRecognizerConfig(
                modelConfig = OfflineModelConfig(
                    // the language is set, so English speech into a Japanese session is not answered in English. ITN
                    // off: its output is dictated Japanese with a space before every particle, and the lost-word repair
                    // reads the text the model wrote, so the text as written is what it expects
                    senseVoice = OfflineSenseVoiceModelConfig(dir("model.int8.onnx"), m.language, false, QnnConfig()),
                    tokens = dir("tokens.txt"), numThreads = threads, modelType = "sense_voice",
                ),
            )
            AsrModels.Kind.WHISPER -> OfflineRecognizerConfig(
                modelConfig = OfflineModelConfig(
                    whisper = OfflineWhisperModelConfig(encoder = dir("encoder.int8.onnx"), decoder = dir("decoder.int8.onnx"),
                        language = m.language, task = "transcribe"),
                    tokens = dir("tokens.txt"), numThreads = threads, modelType = "whisper",
                ),
            )
            AsrModels.Kind.TRANSDUCER -> OfflineRecognizerConfig(
                featConfig = FeatureConfig(sampleRate = 16_000, featureDim = 80),
                modelConfig = OfflineModelConfig(
                    transducer = OfflineTransducerModelConfig(
                        encoder = dir("encoder.int8.onnx"),
                        decoder = dir(m.files.first { it.name.startsWith("decoder") }.name),
                        joiner = dir("joiner.int8.onnx"),
                    ),
                    tokens = dir("tokens.txt"), numThreads = threads, modelType = "transducer",
                ),
                // a little more accurate than greedy_search for a third more time, on a decode that is a few percent
                // of real time (measured: Japanese CER 14.4% -> 13.7%)
                decodingMethod = m.decode ?: "greedy_search",
                maxActivePaths = 4,
            )
            AsrModels.Kind.PARAFORMER -> OfflineRecognizerConfig(
                modelConfig = OfflineModelConfig(
                    paraformer = OfflineParaformerModelConfig(dir("model.int8.onnx"), QnnConfig()),
                    tokens = dir("tokens.txt"), numThreads = threads, modelType = "paraformer",
                ),
            )
            AsrModels.Kind.QWEN3_ASR -> OfflineRecognizerConfig(
                // its conv frontend takes a 128-dim feature, not the 80 of the other models
                featConfig = FeatureConfig(sampleRate = 16_000, featureDim = 128),
                modelConfig = OfflineModelConfig(
                    qwen3Asr = OfflineQwen3AsrModelConfig(
                        convFrontend = dir("conv_frontend.onnx"), encoder = dir("encoder.int8.onnx"),
                        decoder = dir("decoder.int8.onnx"), tokenizer = dir("tokenizer"),
                        // greedy at the lowest temperature: the same line for the same audio, like the other models
                        maxTotalLen = 512, maxNewTokens = 128, temperature = 1e-6f, topP = 0.8f, seed = 42,
                    ),
                    numThreads = threads, modelType = "qwen3_asr",
                ),
                decodingMethod = "greedy_search",
            )
        }
    }
}

/**
 * [timed]: the model gives each token's time ([Recognition.of] reads them; Whisper's come all zero, so it gives none).
 */
class SherpaAsr(private val rec: OfflineRecognizer, private val timed: Boolean) : Asr {
    override fun recognize(samples: FloatArray): String = recognizeTimed(samples).text

    override fun recognizeTimed(samples: FloatArray): Recognition {
        val s = rec.createStream()
        try {
            s.acceptWaveform(Recognition.padded(samples), 16_000)
            rec.decode(s)
            val r = rec.getResult(s)
            return if (timed) Recognition.of(r.text, r.tokens, r.timestamps, Recognition.PAD_S) else Recognition(r.text, null)
        } finally {
            s.release()
        }
    }

    fun release() = rec.release()
}

/** Silero VAD used only for per-frame speech probability; segmentation is done by [Segmenter]. */
class SileroProb(assets: AssetManager) {
    private val vad = Vad(
        assets,
        VadModelConfig(
            sileroVadModelConfig = SileroVadModelConfig(model = VAD, windowSize = 512),
            sampleRate = 16_000,
            numThreads = 1,
        ),
    )
    fun prob(frame: FloatArray): Float = vad.compute(frame)
    fun release() = vad.release()
}
