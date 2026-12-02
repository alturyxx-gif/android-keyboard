package org.futo.inputmethod.latin.tap

/**
 * The space bar hit instead of a letter above it ("eve ing" for "evening") or a space that
 * shouldn't be there ("some thing"): the word before the space went in on its own, so the
 * usual correction (which only looks at the word being typed) can't see the whole word.
 *
 * When the word being typed isn't a word, this joins it with the word before, with one of the
 * letters above the space bar or with nothing in between, and offers the joined word. Choosing
 * it (or autocorrect on space) replaces both pieces; backspace right after puts them back.
 */
object WordMerge {
    /** [removeBefore]: the text before the typed piece that the merged word replaces ("eve ") */
    data class Candidate(val merged: String, val removeBefore: String, val typed: String, val autocorrect: Boolean)

    /** The joined word must be at least this common (0..255) to be offered */
    var MIN_FREQUENCY = 40
    /** ...and this common to be applied by autocorrect */
    var AUTO_FREQUENCY = 60

    /** The last computed candidate, for InputLogic to apply when the merged word is committed */
    @Volatile
    var pending: Candidate? = null

    /**
     * [textBefore]: the text before the cursor (with or without the typed piece at its end).
     * [isWord] is the dictionary check; [frequency] 0..255, negative if unknown.
     * [typedIsWord]: the piece being typed is a word on its own (then the join is only offered).
     * [typedSuggestions]: the dictionary's corrections for the piece, best first.
     */
    fun find(textBefore: String, typed: String, letters: Set<Char>, isWord: (String) -> Boolean,
             frequency: (String) -> Int, typedIsWord: Boolean, typedSuggestions: List<String> = emptyList()): Candidate? {
        if (typed.isEmpty() || !typed.all { it.isLetter() }) return null
        val before = if (textBefore.endsWith(typed)) textBefore.dropLast(typed.length) else textBefore
        // Exactly one space between the pieces
        if (!before.endsWith(" ") || before.endsWith("  ")) return null
        val prevEnd = before.length - 1
        var start = prevEnd
        while (start > 0 && before[start - 1].isLetter()) start--
        val prev = before.substring(start, prevEnd)
        if (prev.isEmpty()) return null
        // The word before must start a word (not "x.com ing", "#tag ing")
        if (start > 0 && !before[start - 1].isWhitespace()) return null
        if (prev.length + typed.length < 4) return null
        val prevIsWord = isWord(prev) || isWord(prev.lowercase())
        if (prevIsWord && typedIsWord) return null

        var best: String? = null
        var bestFreq = -1
        for (gap in listOf("") + letters.map { it.toString() }) {
            val joined = prev + gap + typed
            val f = maxOf(frequency(joined), frequency(joined.lowercase()))
            if (f < MIN_FREQUENCY) continue
            if (!isWord(joined) && !isWord(joined.lowercase())) continue
            if (f > bestFreq) { bestFreq = f; best = joined }
        }
        val merged = best ?: return null
        // 1-2 letter pieces ("re", "ts") are often meant as they are: only offered
        val auto = !typedIsWord && typed.length >= 3 && bestFreq >= AUTO_FREQUENCY &&
            slipOf(typed, typedSuggestions, frequency).let { it == null || it < bestFreq }
        return Candidate(merged, "$prev ", typed, auto)
    }

    /**
     * The piece is one slipped letter away from a word ("ivw" -> "ive"/"I've", same length, one
     * letter changed or two swapped): that word's frequency, or null. A typo of a word gets fixed
     * as itself rather than joined, unless the joined word is more common.
     */
    fun slipOf(typed: String, suggestions: List<String>, frequency: (String) -> Int): Int? {
        val t = typed.lowercase()
        return suggestions.take(3).filter { s ->
            val w = s.replace("'", "").lowercase()
            w.length == t.length && w != t && FuzzySplit.editDistance(t, w) <= 1f
        }.maxOfOrNull { maxOf(frequency(it), frequency(it.lowercase())) }
    }

    /** At commit: true when [committed] is the pending join for [typed] and the text still matches */
    fun applies(c: Candidate?, committed: String, typed: String, textBeforeIncludingTyped: CharSequence?): Boolean {
        if (c == null || textBeforeIncludingTyped == null) return false
        if (committed != c.merged || typed != c.typed) return false
        val expect = c.removeBefore + typed
        if (!textBeforeIncludingTyped.endsWith(expect)) return false
        val i = textBeforeIncludingTyped.length - expect.length
        return i == 0 || !textBeforeIncludingTyped[i - 1].isLetterOrDigit()
    }
}
