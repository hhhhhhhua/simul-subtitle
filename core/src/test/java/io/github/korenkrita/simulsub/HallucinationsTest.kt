package io.github.korenkrita.simulsub

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HallucinationsTest {
    /** The text straight out of the recognizer, for the cases a line survives as it is. */
    private fun clean(s: String) = Hallucinations.clean(s, null).text

    @Test
    fun aNotesInBracketsAreNoLine() {
        // Whisper writes noise as a parenthesised English note (asr.md: "(cricket)", "(speaking in foreign language)")
        assertEquals("", clean("(cricket)"))
        assertEquals("", clean("(speaking in foreign language)"))
        assertEquals("", clean(" (applause) "))
        assertEquals("", clean("（拍手）"))
        assertEquals("", clean("（無音）"))
        assertEquals("", clean("（…）"))
        assertEquals("", clean("()"))
        assertEquals("", clean("【BGM】"))
        // a one-character aside is the model's ("（笑）"): a person's is "（笑い）" or "（笑）" inside a real line
        assertEquals("", clean("（笑）"))
        // a quote with real words in it is the speaker's: 「」 is no note by itself
        assertEquals("「はい、そうです」", clean("「はい、そうです」"))
    }

    @Test
    fun aRealLineKeepsItsWordsBesideANote() {
        assertEquals("おい", clean("おい(笑)"))
        assertEquals("それな", clean("(cricket) それな"))
        assertEquals("ゲーム", clean("（BGM）ゲーム"))
        assertEquals("二人きりになったとたん", clean("（字幕）二人きりになったとたん"))
        // the speaker's own parenthesised words stay: a Japanese aside of a real word, a number
        assertEquals("はい（笑い）", clean("はい（笑い）"))
        assertEquals("あと（20分）", clean("あと（20分）"))
        // but a one-character annotation goes wherever it stands
        assertEquals("はい", clean("はい（笑）"))
        // no speech beside the note: no line
        assertEquals("", clean("(music) 🎵 (applause)"))
    }

    @Test
    fun emojiAndNotesAreNotWords() {
        assertEquals("", clean("👍👍"))
        assertEquals("", clean("❤️"))
        // a pictograph among real words goes, the words stay
        assertEquals("それな", clean("👍 それな"))
        // a symbol a streamer uses is no emoji
        assertEquals("→それな", clean("→それな"))
    }

    @Test
    fun closingLinesFromNoiseAreNoLine() {
        assertEquals("", clean("ご視聴ありがとうございました"))
        assertEquals("", clean("ご視聴ありがとうございました。"))
        assertEquals("", clean("Thank you for watching!"))
        assertEquals("", clean("チャンネル登録お願いします"))
        // a streamer's real "ありがとうございました" is not the closing
        assertEquals("ありがとうございました", clean("ありがとうございました"))
    }

    @Test
    fun aDecoderLoopIsCutToItsUnit() {
        assertEquals("ああ", clean("あああああ"))
        assertEquals("そう", clean("そうそうそうそうそう"))
        assertEquals("ありがとう", clean("ありがとうありがとうありがとうありがとう"))
        // 2 or 3 copies can be what the speaker said
        assertEquals("だめだめ", clean("だめだめ"))
        assertEquals("そうそうそう", clean("そうそうそう"))
        // laughter the speaker's chat writes goes on ("HAHAHAHA"); a longer run is a loop
        assertEquals("HAHAHAHA", clean("HAHAHAHA"))
        assertEquals("HA", clean("HAHAHAHAHAHAHAHA"))
    }

    @Test
    fun whatASpeakerReallySaysStays() {
        for (line in listOf("はい", "そうですね", "SCありがとうございます", "WWW それな", "あっ", "んっ", "うるさい", "どうも THANK YOU"))
            assertEquals(line, clean(line))
    }

    @Test
    fun tagsAreRemoved() {
        // SenseVoice's sound tags (ITN off); a line of tags alone is no speech
        assertEquals("", clean("<|BGM|>"))
        assertEquals("", clean("<|Applause|><|Laughter|>"))
        assertEquals("ありがとう", clean("<|Laughter|>ありがとう"))
    }

    @Test
    fun piecesFollowTheText() {
        // the note's piece goes; the others keep their times, which the loss repair reads
        val r = Hallucinations.clean("おい(笑)", listOf(Piece("おい", 0.1f), Piece("(笑)", 0.4f)))
        assertEquals("おい", r.text)
        assertEquals(listOf("おい"), r.pieces!!.map { it.text })
        assertEquals(listOf(0.1f), r.pieces!!.map { it.t })
        // a line with nothing to remove keeps its pieces as they are
        val same = Hallucinations.clean("ありがとう", listOf(Piece("ありがとう", 0.2f)))
        assertEquals("ありがとう", same.text)
        assertEquals(0.2f, same.pieces!![0].t)
        // nothing left: no pieces at all
        assertNull(Hallucinations.clean("(cricket)", listOf(Piece("(cricket)", 0.1f))).pieces)
    }
}
