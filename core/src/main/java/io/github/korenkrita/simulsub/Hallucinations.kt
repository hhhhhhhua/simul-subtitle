package io.github.korenkrita.simulsub

/**
 * Removes what an ASR model writes when it heard no speech: a note in brackets ("(cricket)", "(speaking in foreign
 * language)", "（拍手）"), emoji, the closing lines Whisper produces out of noise ("ご視聴ありがとうございました"), and a
 * unit the decoder got stuck repeating ("あああああ", "そうそうそうそうそう"). Pure text: no model, no delay, and the same
 * rules for every language, as [Recognition.englishOnly] is.
 *
 * What a speaker may really say stays: laughter ("HAHA", "WWW", the [KEEP_LATIN] abbreviations), a short "あっ" or
 * "んっ", and a repeat of 2 or 3 ("だめだめ", "そうそう") — only 4 or more copies back to back are a loop. A line that
 * has any real word beside a note keeps that word ("おい(笑)" keeps おい); a line of nothing else is no line: it is
 * returned as "", which the pipeline shows as an empty recognition — no draft, no translation, no context.
 */
object Hallucinations {
    /** A character of a line that is speech: a letter or a digit (kana, kanji, Latin). */
    private fun word(c: Char) = c.isLetterOrDigit()

    /** A bracket note of exactly these words is the model's: "（拍手）" "（無音）" "（字幕）". */
    private val NOTE_WORDS = setOf("拍手", "無音", "沈黙", "音楽", "歓声", "笑い声", "BGM", "bgm", "字幕")

    /** SenseVoice writes sounds as tags when ITN is off: "<|BGM|>", "<|Applause|>", "<|Laughter|>". */
    private val TAG = Regex("""<\|[^|]*\|>""")

    /**
     * Emoji and pictographs, and what a ZWJ or a variation selector leaves behind once they are gone. Not U+2600–U+27BF
     * as a whole: it holds the Japanese symbols a streamer uses ("→", "☆", "♪", "◎").
     */
    private val EMOJI_RANGES = listOf(
        0x1F000..0x1FAFF, 0x2600..0x26FF, 0x2702..0x27B0, 0x2B00..0x2BFF, 0x200D..0x200D, 0xFE0E..0xFE0F, 0x20E3..0x20E3,
    )

    /**
     * Closing lines Whisper writes from noise, normalized (lowercase, letters and digits only). Matched as a whole
     * line only: a streamer really says "ありがとうございました", never "ご視聴ありがとうございました" of a clip.
     */
    private val CLOSING = setOf(
        "ご視聴ありがとうございました", "ご視聴ありがとうございます", "最後までご視聴いただきありがとうございました",
        "チャンネル登録お願いします", "チャンネル登録よろしくお願いします", "高評価チャンネル登録お願いします",
        "thankyouforwatching", "thanksforwatching", "pleasesubscribe", "likesubscribe",
    )

    /**
     * [text] (one recognition of one segment) with the model's noise output removed; "" when nothing is left. [pieces]
     * keep their times and lose what the text loses, so a later loss repair cannot bring the removed text back.
     */
    fun clean(text: String, pieces: List<Piece>?): Recognition {
        var t = TAG.replace(text, "")
        t = withoutEmoji(t).replace(Regex(" {2,}"), " ").trim()
        if (t.isBlank()) return Recognition("", null)
        // the whole line in one bracket pair: a note ("（）", "(BGM)"), a tag alone, or a subtitler's note of the model's
        // training data ("（字幕）二人きりになったとたん…"), whatever the language. Not 「」, where a line of its own may
        // be what the speaker said ("「はい、そうです」")
        if (unwrap(t) != null) return Recognition("", null)
        t = stripNotes(t).replace(Regex(" {2,}"), " ").trim()
        if (t.none(::word)) return Recognition("", null)
        if (normalized(t) in CLOSING) return Recognition("", null)
        t = collapseRepeats(t).trim()
        if (t.none(::word)) return Recognition("", null)
        if (t == text) return Recognition(text, pieces)
        // a piece that was a note all along goes; the others keep their time (the loss repair reads only the times)
        val kept = pieces?.mapNotNull { p ->
            val s = stripNotes(TAG.replace(withoutEmoji(p.text), "")).replace(Regex(" {2,}"), " ").trim()
            if (s.isBlank() && p.text.isNotBlank()) null else Piece(s, p.t)
        }
        return Recognition(t, kept)
    }

    /** [s] without emoji; by code point, as an emoji outside the BMP is two UTF-16 chars. */
    fun withoutEmoji(s: String): String {
        val out = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            val cp = s.codePointAt(i)
            val n = Character.charCount(cp)
            if (EMOJI_RANGES.none { cp in it }) out.append(s, i, i + n)
            i += n
        }
        return out.toString()
    }

    private fun emoji(s: String) = EMOJI_RANGES.any { cp -> s.codePoints().anyMatch { it in cp } }

    /** [s] lowercase, letters and digits only: what [CLOSING] is compared in. */
    private fun normalized(s: String) = s.filter { it.isLetterOrDigit() }.lowercase()

    /**
     * The inside of [text] when one bracket pair wraps all of it, else null. Not 「」 or 『』: a quote there can be the
     * speaker's line itself ("「はい、そうです」"); a model's note in them has a body [isNote] removes anywhere.
     */
    private fun unwrap(text: String): String? {
        if (text.length < 2) return null
        val open = text.first()
        val close = when (open) {
            '(' -> ')'; '（' -> '）'; '[' -> ']'; '【' -> '】'; else -> return null
        }
        if (text.last() != close) return null
        var depth = 0
        for (i in text.indices) {
            when (text[i]) {
                open -> depth++
                close -> { depth--; if (depth == 0 && i != text.lastIndex) return null }
            }
            if (depth < 0) return null
        }
        return if (depth == 0) text.substring(1, text.lastIndex) else null
    }

    /** [text] without its bracket notes that are the model's (see [isNote]). */
    fun stripNotes(text: String): String {
        val out = StringBuilder()
        var i = 0
        while (i < text.length) {
            // 「」 too: the model wraps a note in them, and [isNote] keeps the speaker's own line there
            val pair = bracketAt(text, i) ?: quoteAt(text, i)
            if (pair == null) { out.append(text[i++]); continue }
            val (body, end) = pair
            if (!isNote(body)) out.append(text, i, end)
            i = end
        }
        return out.toString()
    }

    /** 「…」 starting at [i]: its body and the index after; null if there is none. */
    private fun quoteAt(text: String, i: Int): Pair<String, Int>? {
        if (text[i] != '「') return null
        val j = text.indexOf('」', i + 1)
        if (j < 0) return null
        return text.substring(i + 1, j) to (j + 1)
    }

    private fun bracketAt(text: String, i: Int): Pair<String, Int>? {
        val close = when (text[i]) {
            '(' -> ')'; '（' -> '）'; '[' -> ']'; '【' -> '】'; else -> return null
        }
        val j = text.indexOf(close, i + 1)
        if (j < 0) return null
        return text.substring(i + 1, j) to (j + 1)
    }

    /**
     * The model's note, not the speaker's aside: a body with no letter or digit at all ("（）", "（…）", emoji), one of
     * [NOTE_WORDS] ("（拍手）"), a Latin-only one — Whisper writes its notes in English ("(cricket)", "(speaking in
     * foreign language)", "(BGM)") — or a one-character aside ("（笑）", an annotation of the transcript, not a word). A
     * body with Japanese words of its own ("（笑い）", "（20分）") is kept.
     */
    private fun isNote(body: String): Boolean {
        val b = body.trim()
        if (b.none(::word)) return true
        val latin = b.all { it in 'A'..'Z' || it in 'a'..'z' || it.isWhitespace() || it in ".,'!?-—…" }
        if (latin) return true
        if (b.length == 1) return true
        return NOTE_WORDS.any { b.replace(" ", "") == it }
    }

    /**
     * A unit repeated 4 or more times back to back, a decoder loop: one copy stays, or two of a single character
     * ("ああ"). Fewer copies can be what the speaker said ("だめだめ", "そうそう"), so they stay, and a Latin run needs
     * 6 ("HAHAHAHA" is laughter the streamer's chat writes; a loop of it is longer).
     */
    fun collapseRepeats(text: String): String {
        val out = StringBuilder()
        var i = 0
        while (i < text.length) {
            var done = false
            for (len in minOf(20, text.length - i) downTo 1) {
                val unit = text.substring(i, i + len)
                if (unit.none(::word)) continue
                val latin = unit.all { !word(it) || it in 'A'..'Z' || it in 'a'..'z' || it.isDigit() }
                val need = if (latin) 6 else 4
                var n = 1
                while (i + (n + 1) * len <= text.length && text.regionMatches(i + n * len, unit, 0, len)) n++
                if (n >= need) {
                    out.append(if (unit.length == 1) unit.repeat(2) else unit)
                    i += n * len; done = true
                    break
                }
            }
            if (!done) out.append(text[i++])
        }
        return out.toString()
    }
}
