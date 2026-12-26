package io.github.korenkrita.simulsub

import java.io.File

/**
 * The speech recognition models a user can pick from, per spoken language: the five that ship inside the app (ja, en,
 * zh, ko, ja-en), and the others tried here (or wanted) that are downloaded on the phone when picked. Every file's size and SHA-256 is
 * pinned, so a download is either the official model or refused.
 *
 * The catalogue is data only (no platform code): the app and the desktop read it, and [asrSpec] turns an entry into
 * what [Recognition.of] and the pipeline expect.
 */
object AsrModels {
    /** How a model's files are fed to sherpa-onnx. */
    enum class Kind(val label: String) {
        /** ReazonSpeech zipformer: a transducer with byte-level BPE Japanese tokens and per-token times */
        TRANSDUCER("ReazonSpeech"),
        /** Whisper: fixed 10 s windows, no usable token times */
        WHISPER("Whisper"),
        /** SenseVoice: one CTC model, one token per character, with its time */
        SENSE_VOICE("SenseVoice"),
        /**
         * Qwen3-ASR: a speech encoder feeding an LLM decoder that writes the text (with punctuation and kanji as a
         * writer would). No usable token times, and a decode costs seconds: [Model.finalOnly].
         */
        QWEN3_ASR("Qwen3-ASR"),
        /** Paraformer: one CTC model with BPE tokens (English words split by @@) and no usable token times */
        PARAFORMER("Paraformer"),
    }

    /** [url], [size] and [sha256] pin one file of a model. */
    class FileSpec(val name: String, val url: String, val size: Long, val sha256: String)

    /**
     * One recognition model. [dir] is where its files live (under the app's models root or its files directory);
     * [builtIn] = shipped in the app, no download needed. [lang] null: a model for 不确定 (Japanese or English; the
     * ReazonSpeech ja-en one hears both, Qwen3-ASR hears many). [decode] is the transducer's decoding method (null for the other kinds).
     */
    class Model(
        val id: String,
        val name: String,
        val note: String,
        val lang: Lang?,
        val kind: Kind,
        val dir: String,
        val files: List<FileSpec>,
        val builtIn: Boolean,
        val decode: String? = null,
        /** the model's language parameter (Whisper, SenseVoice): "ja", "en", or "" for the language it is built for */
        val language: String = "",
        /** the model's report when measured: Japanese = reading CER on the test clips, English = WER */
        val errorRate: String? = null,
        /** from the measured decode time: 0.04 = four percent of the audio's length */
        val realTime: String? = null,
        /**
         * Only a finished sentence is recognized, not the drafts while the speaker talks: one decode of this model
         * costs seconds, and a draft is recognized again and again. Null = drafts too.
         */
        val finalOnly: String? = null,
    ) {
        val mb: Long get() = files.sumOf { it.size } / 1_000_000
    }

    private const val HF = "https://huggingface.co/csukuangfj"

    // pinned revisions, so a file's size and hash never change under us
    private const val REAZON_JA_EN = "$HF/reazonspeech-k2-v2-ja-en/resolve/12b44671ff48b9aed622551d64e02fea9a2cf870"
    private const val REAZON_JA = "$HF/reazonspeech-k2-v2/resolve/7ebed8f70b8ef67f656aa08e3084e5885202d0e6"
    private const val SENSE_VOICE = "$HF/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17/resolve/2365baeacb507f821a0c8120fcee3d484dba7a07"
    private const val WHISPER_BASE_EN = "$HF/sherpa-onnx-whisper-base.en/resolve/59eea950fc76df2453efb57e6c0fd334548e8ffe"
    private const val WHISPER_SMALL = "$HF/sherpa-onnx-whisper-small/resolve/8f3c18b358db4d1f2fc1eae49d75cd20989e4309"
    private const val WHISPER_TINY_EN = "$HF/sherpa-onnx-whisper-tiny.en/resolve/d026532c022fa99fd789d6b32446a1df7b6bfc43"
    // Qwen/Qwen3-ASR-0.6B, exported to ONNX and quantized to int8 for sherpa-onnx by csukuangfj2; the revision and
    // hashes below are that repo's 2026-03-25 export (all seven files as pinned, sizes summed: 941 MB)
    private const val QWEN3_ASR_JA = "https://huggingface.co/csukuangfj2/sherpa-onnx-qwen3-asr-0.6B-int8-2026-03-25/resolve/68818b2313fe77bd06f6a7c5068ff3ef59d02b8a"
    // FunASR Paraformer (speech_paraformer_asr_nat-zh-cn-16k-common-vocab8358) exported to sherpa-onnx for the phone:
    // the compact Chinese model measured here (5 s of audio decodes in about 0.1 s, 4 threads)
    private const val PARAFORMER_ZH_SMALL = "$HF/sherpa-onnx-paraformer-zh-small-2024-03-09/resolve/63ddc3cd0f2810b68289a7b3876e62ef5d53d6df"
    // zipformer trained on KsponSpeech (johnBamma/icefall-asr-ksponspeech-zipformer-2024-06-24), exported to
    // sherpa-onnx; int8 encoder 71 MB, 3.5 s of audio decodes in about 0.14 s (4 threads)
    private const val ZIPFORMER_KO = "https://huggingface.co/k2-fsa/sherpa-onnx-zipformer-korean-2024-06-24/resolve/4eecf29bd7799383116985ee57ec79239dbab8b4"

    /** A ReazonSpeech zipformer's four files; [decoderInt8]: its decoder is the int8 quantisation. */
    private fun reazon(base: String, dir: String, decoderInt8: Boolean, builtIn: Boolean) = Model(
        id = dir, name = if (decoderInt8) "ReazonSpeech 纯日语" else "ReazonSpeech ja-en（兼听）", lang = if (decoderInt8) Lang.JA else null,
        note = if (decoderInt8) "只听日语；英文语音进来时只会给出「はい」之类的日语词" else "一个模型同时听日语和英语，听英语时会冒出日语词",
        kind = Kind.TRANSDUCER, dir = dir, builtIn = builtIn, decode = "modified_beam_search",
        errorRate = if (decoderInt8) "约 10%" else "10.5%",
        realTime = "0.03–0.05×",
        files = listOf(
            FileSpec("encoder.int8.onnx", "$base/encoder-epoch-${if (decoderInt8) "99" else "35"}-avg-1.int8.onnx",
                if (decoderInt8) 154670139 else 70876409,
                if (decoderInt8) "2c7bd08a8a99f9ddd0d9e458456577b1f6279214e51426f114f9eced44c54e1d" else "ead1579e118b821a767242a8eb9272634b0e63ba16f8dfc4d126732406eae268"),
            FileSpec(if (decoderInt8) "decoder.int8.onnx" else "decoder.onnx",
                "$base/decoder-epoch-${if (decoderInt8) "99" else "35"}-avg-1${if (decoderInt8) ".int8" else ""}.onnx",
                if (decoderInt8) 2959337 else 5165084,
                if (decoderInt8) "8f0bff94d38797b03b762634ed03211a8e303d06cc4603cdd0cf4199d6eb1485" else "90b60985672df5023e187e9d25aa2dc93abc4286bfacf71a35a78a6b76d88df5"),
            FileSpec("joiner.int8.onnx", "$base/joiner-epoch-${if (decoderInt8) "99" else "35"}-avg-1.int8.onnx",
                if (decoderInt8) 2696970 else 1033417,
                if (decoderInt8) "49cc7ea1d3d35a40a27442db5e89996da64bf0e683a903dce76e99e57a12e4de" else "c7f4ba40a8ae307a6c30b5c06e2570add04466bcb45bab62699f0ec5d00ed495"),
            FileSpec("tokens.txt", "$base/tokens.txt", if (decoderInt8) 45754 else 26631,
                if (decoderInt8) "2c3ac659818a48a0c04010e0593bbc4d7c8a24a054340b01131499c05fd52def" else "144f8a4f639373a1bdf7eabb2437482ef64b0cc5db24ad27cce65f293e4faa24"),
        ),
    )

    /** A Whisper package's encoder, decoder and tokens under [prefix] ("base.en-", "small-"). */
    private fun whisper(base: String, dir: String, prefix: String, lang: Lang, builtIn: Boolean, errorRate: String?, realTime: String) =
        Model(
            id = dir, name = "Whisper $prefix".removeSuffix("-"), lang = lang, note = "Whisper 把停顿较长的音频当 10 秒窗口编码，单句解码稍慢",
            kind = Kind.WHISPER, dir = dir, builtIn = builtIn, language = lang.code, errorRate = errorRate, realTime = realTime,
            files = listOf(
                FileSpec("encoder.int8.onnx", "$base/${prefix}encoder.int8.onnx", if (prefix.startsWith("base")) 29120534 else if (prefix.startsWith("small")) 112442483 else 12937772,
                    if (prefix.startsWith("base")) "ef6b936f4c9b1d90a3b68634b60c4ed8576b26172b33c2535ec0e933c9edb823"
                    else if (prefix.startsWith("small")) "4cbe7b22fa9026b843b60a68640c747de05bafb1a11b57edc0e66c232d9f33a9" else "0ce578b827c94a961aacb8fa14b02f096504b337e5c94be37c36238cbe3e8bc6"),
                FileSpec("decoder.int8.onnx", "$base/${prefix}decoder.int8.onnx", if (prefix.startsWith("base")) 130669978 else if (prefix.startsWith("small")) 262226114 else 89853865,
                    if (prefix.startsWith("base")) "f7162ad6db2dbef16cfaeaa7f945b9d7dd9c1b8d472f6aca82f2273d185e4d41"
                    else if (prefix.startsWith("small")) "acad50b5c782696e91b55914cc5ab4f756f1532f76e22aa6fc615f39fb69a8ee" else "06c0e6ff6348d427e51839219d1c886c18cfdf411e629e33f5e1679bff9c1527"),
                FileSpec("tokens.txt", "$base/${prefix}tokens.txt", if (prefix.startsWith("small")) 816730 else 835554,
                    if (prefix.startsWith("small")) "b34b360dbb493e781e479794586d661700670d65564001f23024971d1f2fa126" else "306cd27f03c1a714eca7108e03d66b7dc042abe8c258b44c199a7ed9838dd930"),
            ),
        )

    /**
     * Every model the app offers, built-in ones first. The ids of the built-in ones are their directories under the
     * bundled models/asr (ja, en, ja-en); downloaded ones live under the app's files directory instead.
     */
    val ALL: List<Model> = listOf(
        // -- built in
        Model(id = "ja", name = "SenseVoice Small", lang = Lang.JA, kind = Kind.SENSE_VOICE, dir = "ja", builtIn = true,
            language = "ja", note = "日本语识别在自己的测评里最准；听不清的年轻人口语仍会出错",
            errorRate = "4.7–5.0%", realTime = "0.06×",
            files = listOf(
                FileSpec("model.int8.onnx", "$SENSE_VOICE/model.int8.onnx", 239233841, "c71f0ce00bec95b07744e116345e33d8cbbe08cef896382cf907bf4b51a2cd51"),
                FileSpec("tokens.txt", "$SENSE_VOICE/tokens.txt", 315894, "f449eb28dc567533d7fa59be34e2abca8784f771850c78a47fb731a31429a1dc"),
            )),
        whisper(WHISPER_BASE_EN, "en", "base.en-", Lang.EN, builtIn = true, errorRate = "19.1%", realTime = "0.09–0.17×"),
        Model(id = "zh", name = "Paraformer 中文", lang = Lang.ZH, kind = Kind.PARAFORMER, dir = "zh", builtIn = true,
            language = "zh",
            note = "FunASR Paraformer 中文小模型，中英混说也能听；单句 5 秒约 0.1 秒解完，没有逐词时间戳",
            errorRate = null, realTime = "0.02×",
            files = listOf(
                FileSpec("model.int8.onnx", "$PARAFORMER_ZH_SMALL/model.int8.onnx", 81828675,
                    "3ef6c19369b912f7caf3cef8e545c5ccd1a33d9d7ec792a46668dc41c4b229ec"),
                FileSpec("tokens.txt", "$PARAFORMER_ZH_SMALL/tokens.txt", 75352,
                    "4b2d964e18b9cf139b473003b6698fb2ed9a2a5ec55b93daa677b28f578897aa"),
            )),
        Model(id = "ko", name = "Zipformer 韩语", lang = Lang.KO, kind = Kind.TRANSDUCER, dir = "ko", builtIn = true,
            decode = "modified_beam_search",
            note = "KsponSpeech 训练的韩语 Zipformer，单句 3.5 秒约 0.14 秒解完；没有逐词时间戳",
            errorRate = null, realTime = "0.04×",
            files = listOf(
                FileSpec("encoder.int8.onnx", "$ZIPFORMER_KO/encoder-epoch-99-avg-1.int8.onnx", 70784728,
                    "8b196d723421a0513c98ec25da2c43420c029e817f5e4a90b29ff80291c0af2b"),
                FileSpec("decoder.int8.onnx", "$ZIPFORMER_KO/decoder-epoch-99-avg-1.int8.onnx", 2844692,
                    "2cc8c04ea080a657c18ebc59702e6b049cef08163eba5d68ac5bf707925cb0fb"),
                FileSpec("joiner.int8.onnx", "$ZIPFORMER_KO/joiner-epoch-99-avg-1.int8.onnx", 2581421,
                    "eb654db1ea2cc9d63474855f65958b6059084692a9f2eb4f3812aceb1e416a20"),
                FileSpec("tokens.txt", "$ZIPFORMER_KO/tokens.txt", 60246,
                    "016bdf0965029263b7ad01b742366ee542ef0bef38261510e8176ff6f2e9e668"),
            )),
        reazon(REAZON_JA_EN, "ja-en", decoderInt8 = false, builtIn = true),
        // -- downloaded when picked
        reazon(REAZON_JA, "ja-reazon", decoderInt8 = true, builtIn = false),
        Model(id = "ja-qwen", name = "Qwen3-ASR 0.6B", lang = null, kind = Kind.QWEN3_ASR, dir = "ja-qwen", builtIn = false,
            note = "30 种语言的多语模型，日语口语和生词比 ReazonSpeech 准；只用来说完的整句（不显示边说边出的草稿），每句要解码几秒，开始前要多加载一会儿",
            errorRate = null, realTime = null,
            finalOnly = "这个模型只用来说完的整句：先按实际语速把草稿关掉，说完一句才识别、翻译、上屏；开始字幕时多加载几秒。",
            files = listOf(
                FileSpec("conv_frontend.onnx", "$QWEN3_ASR_JA/conv_frontend.onnx", 44148281,
                    "d22dc4423e0940e49884e903d2ea2f7e5567c14fc1aed97e4e26d6b8f208ef9e"),
                FileSpec("encoder.int8.onnx", "$QWEN3_ASR_JA/encoder.int8.onnx", 182491662,
                    "60748d3e6744a57c9c91e1b17424a6c2990567e8adceb0783940c03ed98fa9d9"),
                FileSpec("decoder.int8.onnx", "$QWEN3_ASR_JA/decoder.int8.onnx", 755914231,
                    "4f6885be5959ae26af3089d38ee7972c5fafbeeb1cf8d5e76eab6d8b61ca5771"),
                FileSpec("tokenizer/merges.txt", "$QWEN3_ASR_JA/tokenizer/merges.txt", 1671853,
                    "8831e4f1a044471340f7c0a83d7bd71306a5b867e95fd870f74d0c5308a904d5"),
                FileSpec("tokenizer/vocab.json", "$QWEN3_ASR_JA/tokenizer/vocab.json", 2776833,
                    "ca10d7e9fb3ed18575dd1e277a2579c16d108e32f27439684afa0e10b1440910"),
                FileSpec("tokenizer/tokenizer_config.json", "$QWEN3_ASR_JA/tokenizer/tokenizer_config.json", 12487,
                    "4942d005604266809309cabc9f4e9cb89ce855d59b14681fdc0e1cc62ea26c4c"),
            )),
        whisper(WHISPER_SMALL, "en-whisper-small", "small-", Lang.EN, builtIn = false, errorRate = "16.2%", realTime = "0.6–1.0×"),
        whisper(WHISPER_TINY_EN, "en-whisper-tiny", "tiny.en-", Lang.EN, builtIn = false, errorRate = "27.9%", realTime = "0.1–0.2×"),
    )

    /** The models offered for [lang] (null: 不确定). */
    fun forLang(lang: Lang?): List<Model> = ALL.filter { it.lang == lang }

    /** The model of [lang] to use when the user picked none: the first built-in one, else the first. */
    fun defaultFor(lang: Lang?): Model? = forLang(lang).firstOrNull { it.builtIn } ?: forLang(lang).firstOrNull()

    fun byId(id: String?): Model? = ALL.firstOrNull { it.id == id }

    /** The model with [id] among those for [lang]; null when that is not one of them: the language's default. */
    fun picked(lang: Lang?, id: String?): Model? = forLang(lang).firstOrNull { it.id == id } ?: defaultFor(lang)

    /** Where a model's files are: the bundled assets (built in) or [filesRoot]/asr/[id] (downloaded). */
    fun modelDir(filesRoot: File, m: Model): File = if (m.builtIn) File("models/asr/${m.dir}") else File(filesRoot, "asr/${m.dir}")

    /** True when every file of [m] is present at its pinned size (cheap: no hashing; for drawing the model list). */
    fun present(filesRoot: File, m: Model): Boolean = m.files.all { File(modelDir(filesRoot, m), it.name).let { f -> f.isFile && f.length() == it.size } }

    /** True when every file of [m] is present at its pinned size and hash in [modelDir] (reads every byte). */
    fun installed(filesRoot: File, m: Model): Boolean = m.files.all { f ->
        val file = File(modelDir(filesRoot, m), f.name)
        file.isFile && file.length() == f.size && runCatching { file.sha256() == f.sha256 }.getOrDefault(false)
    }
}

private fun File.sha256(): String {
    val md = java.security.MessageDigest.getInstance("SHA-256")
    inputStream().use { input ->
        val buf = ByteArray(1 shl 16)
        while (true) {
            val n = input.read(buf)
            if (n <= 0) break
            md.update(buf, 0, n)
        }
    }
    return md.digest().joinToString("") { "%02x".format(it) }
}
