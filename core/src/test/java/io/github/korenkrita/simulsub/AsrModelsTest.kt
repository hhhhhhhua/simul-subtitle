package io.github.korenkrita.simulsub

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class AsrModelsTest {
    @Test
    fun everyLanguageHasABuiltInDefaultThenTheOthers() {
        for (lang in Lang.SOURCES) {
            val models = AsrModels.forLang(lang)
            assertTrue("$lang has a model", models.isNotEmpty())
            assertTrue("$lang's default is built in", AsrModels.defaultFor(lang)!!.builtIn)
            // Japanese and English also offer a model to download; Chinese and Korean have their one built-in
            if (lang != Lang.ZH && lang != Lang.KO) assertTrue("$lang has its models", models.size >= 2)
            assertTrue("ids are unique", models.map { it.id }.toSet().size == models.size)
        }
    }

    @Test
    fun everyModelPinsItsFiles() {
        for (m in AsrModels.ALL) {
            assertTrue("${m.id} has files", m.files.isNotEmpty())
            for (f in m.files) {
                assertEquals("${m.id}/${f.name}: a full SHA-256", 64, f.sha256.length)
                assertTrue("${m.id}/${f.name}: a size", f.size > 0)
                assertTrue("${m.id}/${f.name}: an https source", f.url.startsWith("https://"))
            }
            // what the engines read the files as
            val tokens = m.files.any { it.name == "tokens.txt" }
            when (m.kind) {
                AsrModels.Kind.SENSE_VOICE -> {
                    assertTrue("${m.id} has a tokens file", tokens)
                    assertTrue("${m.id} model", m.files.any { it.name == "model.int8.onnx" })
                }
                AsrModels.Kind.WHISPER -> {
                    assertTrue("${m.id} has a tokens file", tokens)
                    assertTrue("${m.id} encoder/decoder",
                        m.files.any { it.name == "encoder.int8.onnx" } && m.files.any { it.name == "decoder.int8.onnx" })
                }
                AsrModels.Kind.TRANSDUCER -> {
                    assertTrue("${m.id} has a tokens file", tokens)
                    assertTrue("${m.id} transducer", m.files.any { it.name == "encoder.int8.onnx" } &&
                        m.files.any { it.name.startsWith("decoder") } && m.files.any { it.name == "joiner.int8.onnx" })
                    assertTrue("${m.id} decodes by beam", m.decode == "modified_beam_search")
                }
                AsrModels.Kind.PARAFORMER -> {
                    assertTrue("${m.id} has a tokens file", tokens)
                    assertTrue("${m.id} model", m.files.any { it.name == "model.int8.onnx" })
                }
                // its own BPE tokenizer directory instead of a tokens file
                AsrModels.Kind.QWEN3_ASR -> {
                    assertTrue("${m.id} frontend/encoder/decoder", listOf("conv_frontend.onnx", "encoder.int8.onnx", "decoder.int8.onnx")
                        .all { n -> m.files.any { it.name == n } })
                    assertTrue("${m.id} tokenizer", listOf("vocab.json", "merges.txt", "tokenizer_config.json")
                        .all { n -> m.files.any { it.name == "tokenizer/$n" } })
                    assertTrue("${m.id} is only used for finals", m.finalOnly != null)
                }
            }
        }
    }

    @Test
    fun pickingFallsBackToTheDefault() {
        val ja = AsrModels.defaultFor(Lang.JA)!!
        assertEquals(ja.id, AsrModels.picked(Lang.JA, null)!!.id)
        assertEquals(ja.id, AsrModels.picked(Lang.JA, "no-such-model")!!.id)
        val other = AsrModels.forLang(Lang.JA).first { !it.builtIn }
        assertEquals(other.id, AsrModels.picked(Lang.JA, other.id)!!.id)
    }

    @Test
    fun installedChecksSizeAndHash() {
        val root = Files.createTempDirectory("asr").toFile()
        val m = AsrModels.forLang(Lang.EN).first { !it.builtIn }
        val dir = AsrModels.modelDir(root, m).apply { mkdirs() }
        for (f in m.files) File(dir, f.name).writeText("not the model")
        // wrong size and hash: not installed, no download counted as one
        assertEquals(false, AsrModels.installed(root, m))
        // the built-in ones are the app's assets: nothing to check on disk
        val builtIn = AsrModels.defaultFor(Lang.EN)!!
        assertTrue(builtIn.builtIn)
        root.deleteRecursively()
    }
}
