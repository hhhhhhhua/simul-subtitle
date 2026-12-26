package io.github.korenkrita.simulsub

import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineParaformerModelConfig
import com.k2fsa.sherpa.onnx.OfflineQwen3AsrModelConfig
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
 * The recognizers of [AsrModels] under [root] (the app's resources/models, or ./models from the repo): the models
 * shipped with it in asr/[id], and downloads in asr/[id] of [filesRoot] (the app's data directory).
 */
class SherpaModels(private val root: File, private val threads: Int) {
    private val loaded = HashMap<String, SherpaAsr>()

    /** The model with [AsrModels] [id]; null when it is not installed. */
    fun asr(id: String): Asr? {
        synchronized(loaded) { loaded[id]?.let { return it } }
        val m = AsrModels.byId(id) ?: return null
        val dir = if (m.builtIn) AsrModels.modelDir(root, m)
            // any one of its files (a Qwen3-ASR model's first one is its frontend, not what its recognizer reads by name)
            else AsrModels.modelDir(filesRoot, m).takeIf { File(it, m.files.first().name).isFile } ?: return null
        val rec = runCatching {
            OfflineRecognizer(configOf(m, threads) { name -> File(dir, name).path })
        }.getOrNull() ?: return null
        val asr = SherpaAsr(rec, timed = m.kind == AsrModels.Kind.TRANSDUCER || m.kind == AsrModels.Kind.SENSE_VOICE)
        synchronized(loaded) { return loaded.getOrPut(id) { asr } }
    }

    fun release() = synchronized(loaded) { loaded.values.forEach { it.release() }; loaded.clear() }

    companion object {
        /** Where downloaded models go: the app's data directory, asr/[id] inside it. */
        lateinit var filesRoot: File

        /** The sherpa-onnx config of one model: a ReazonSpeech transducer, Whisper, SenseVoice, or Qwen3-ASR. */
        fun configOf(m: AsrModels.Model, threads: Int, dir: (String) -> String): OfflineRecognizerConfig = when (m.kind) {
            AsrModels.Kind.SENSE_VOICE -> OfflineRecognizerConfig.builder()
                .setOfflineModelConfig(OfflineModelConfig.builder()
                    .setSenseVoice(OfflineSenseVoiceModelConfig.builder().setModel(dir("model.int8.onnx"))
                        .setLanguage(m.language).setInverseTextNormalization(false).build())
                    .setTokens(dir("tokens.txt")).setNumThreads(threads).setModelType("sense_voice").build())
                .build()
            AsrModels.Kind.WHISPER -> OfflineRecognizerConfig.builder()
                .setOfflineModelConfig(OfflineModelConfig.builder()
                    .setWhisper(OfflineWhisperModelConfig.builder().setEncoder(dir("encoder.int8.onnx"))
                        .setDecoder(dir("decoder.int8.onnx")).setLanguage(m.language).setTask("transcribe").build())
                    .setTokens(dir("tokens.txt")).setNumThreads(threads).setModelType("whisper").build())
                .build()
            AsrModels.Kind.TRANSDUCER -> OfflineRecognizerConfig.builder()
                .setOfflineModelConfig(OfflineModelConfig.builder()
                    .setTransducer(OfflineTransducerModelConfig.builder().setEncoder(dir("encoder.int8.onnx"))
                        .setDecoder(dir(m.files.first { it.name.startsWith("decoder") }.name))
                        .setJoiner(dir("joiner.int8.onnx")).build())
                    .setTokens(dir("tokens.txt")).setNumThreads(threads).setModelType("transducer").build())
                .setDecodingMethod(m.decode ?: "greedy_search").setMaxActivePaths(4)
                .build()
            AsrModels.Kind.PARAFORMER -> OfflineRecognizerConfig.builder()
                .setOfflineModelConfig(OfflineModelConfig.builder()
                    .setParaformer(OfflineParaformerModelConfig.builder().setModel(dir("model.int8.onnx")).build())
                    .setTokens(dir("tokens.txt")).setNumThreads(threads).setModelType("paraformer").build())
                .build()
            AsrModels.Kind.QWEN3_ASR -> OfflineRecognizerConfig.builder()
                .setFeatureConfig(FeatureConfig.builder().setSampleRate(16_000).setFeatureDim(128).build())
                .setOfflineModelConfig(OfflineModelConfig.builder()
                    .setQwen3Asr(OfflineQwen3AsrModelConfig.builder()
                        .setConvFrontend(dir("conv_frontend.onnx")).setEncoder(dir("encoder.int8.onnx"))
                        .setDecoder(dir("decoder.int8.onnx")).setTokenizer(dir("tokenizer"))
                        // greedy at the lowest temperature: the same line for the same audio, like the other models
                        .setMaxTotalLen(512).setMaxNewTokens(128).setTemperature(1e-6f).setTopP(0.8f).setSeed(42)
                        .build())
                    .setNumThreads(threads).setModelType("qwen3_asr").build())
                .setDecodingMethod("greedy_search")
                .build()
        }
    }
}

/** [timed]: the model gives each token's time ([Recognition.of] reads them; Whisper's come all zero, so it gives none). */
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
