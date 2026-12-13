package io.github.korenkrita.simulsub

import android.content.res.AssetManager
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig
import com.k2fsa.sherpa.onnx.OfflineTransducerModelConfig
import com.k2fsa.sherpa.onnx.OfflineWhisperModelConfig
import com.k2fsa.sherpa.onnx.QnnConfig
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig

/**
 * The models ship inside the APK (app/src/main/assets, put there by setup.sh), one per spoken language, and sherpa-onnx
 * reads them from the assets directly:
 *   models/asr/ja-en/  encoder.int8.onnx, decoder.onnx, joiner.int8.onnx, tokens.txt  (ReazonSpeech ja-en, 不确定)
 *   models/asr/ja/     model.int8.onnx, tokens.txt  (SenseVoice, Japanese)
 *   models/asr/en/     encoder.int8.onnx, decoder.int8.onnx, tokens.txt  (Whisper base.en)
 *   models/vad/silero_vad.onnx
 */
private const val ASR_DIR = "models/asr"
private const val VAD = "models/vad/silero_vad.onnx"

/** [lang]'s model directory under models/asr; null for a language that has none. */
private fun asrDir(lang: Lang): String? = when (lang) {
    Lang.JA -> "$ASR_DIR/ja"
    Lang.EN -> "$ASR_DIR/en"
    else -> null
}

/** how a language's model is loaded: a ReazonSpeech/Whisper, or a SenseVoice CTC */
private fun isSenseVoice(dir: String) = dir == "$ASR_DIR/ja"

/** ReazonSpeech's one model for both languages; 不确定 uses it, since it hears either. */
private const val ASR_AUTO = "$ASR_DIR/ja-en"

/**
 * The recognizer of one spoken language. Japanese is SenseVoice (it hears Japanese far better); 不确定 is ReazonSpeech
 * ja-en, which hears either; English is Whisper base.en, which hears English far better — its 10 s window is why each
 * piece costs about as much as a three-second one would. All three give token timings, so the pipeline's lost-word
 * repair works for each.
 */
private fun recognizer(assets: AssetManager, dir: String, threads: Int, whisper: Boolean): OfflineRecognizer =
    if (isSenseVoice(dir)) OfflineRecognizer(assets, OfflineRecognizerConfig(
        modelConfig = OfflineModelConfig(
            // the language is set, so English speech into a Japanese session is not answered in English. ITN off: its
            // output is dictated Japanese ("気象庁は？ 雪 や …") with a space before every particle — and the lost-word
            // repair reads the text the model wrote, so a fair one is what it expects
            senseVoice = OfflineSenseVoiceModelConfig("$dir/model.int8.onnx", "ja", false, QnnConfig()),
            tokens = "$dir/tokens.txt", numThreads = threads, modelType = "sense_voice",
        ),
    ))
    else if (whisper) OfflineRecognizer(assets, OfflineRecognizerConfig(
        modelConfig = OfflineModelConfig(
            whisper = OfflineWhisperModelConfig(encoder = "$dir/encoder.int8.onnx", decoder = "$dir/decoder.int8.onnx",
                language = "en", task = "transcribe"),
            tokens = "$dir/tokens.txt", numThreads = threads, modelType = "whisper",
        ),
    ))
    else OfflineRecognizer(assets, OfflineRecognizerConfig(
        featConfig = FeatureConfig(sampleRate = 16_000, featureDim = 80),
        modelConfig = OfflineModelConfig(
            transducer = OfflineTransducerModelConfig(
                encoder = "$dir/encoder.int8.onnx",
                decoder = if (dir == ASR_AUTO) "$dir/decoder.onnx" else "$dir/decoder.int8.onnx",
                joiner = "$dir/joiner.int8.onnx",
            ),
            tokens = "$dir/tokens.txt",
            numThreads = threads,
            modelType = "transducer",
        ),
        // a little more accurate than greedy_search for a third more time on a decode that is a few percent of real
        // time (measured: Japanese CER 14.4% -> 13.7%, 0.04x -> 0.05x of the audio's length)
        decodingMethod = "modified_beam_search",
        maxActivePaths = 4,
    ))

/** The models of every spoken language that is installed. */
class SherpaModels(assets: AssetManager, threads: Int) {
    private val asr = mapOf(
        Lang.JA to SherpaAsr(recognizer(assets, asrDir(Lang.JA)!!, threads, whisper = false), timed = true),
        Lang.EN to SherpaAsr(recognizer(assets, asrDir(Lang.EN)!!, threads, whisper = true), timed = false),
        null to SherpaAsr(recognizer(assets, ASR_AUTO, threads, whisper = false), timed = true),
    )
    fun asr(lang: Lang?): Asr? = asr[lang]
    fun release() = asr.values.forEach { it.release() }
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
