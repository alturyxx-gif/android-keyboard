package org.futo.inputmethod.latin.tap

import org.futo.inputmethod.keyboard.Keyboard

/**
 * Two words typed as one because a letter above the space bar was hit instead of space
 * ("hellobthere" -> "hello there"). FUTO's dictionary only corrects this when the tap was
 * right next to the space bar; this works wherever on the key the tap landed.
 */
object MissedSpaceSplit {
    /** Letters right above the space bar on the current layout (default: QWERTY's c v b n). */
    fun splitLetters(keyboard: Keyboard?): Set<Char> {
        if (keyboard == null) return DEFAULT
        val space = TapKeyResolver.spaceOf(keyboard) ?: return DEFAULT
        val keys = TapKeyResolver.lettersOf(keyboard)
        if (keys.size < 20) return DEFAULT
        val bottom = keys.maxOf { it.top }
        return keys.filter { k ->
            k.top == bottom && k.top < space.top &&
                // at least half the key is over the space bar
                minOf(k.left + k.w, space.left + space.w) - maxOf(k.left, space.left) >= k.w / 2f
        }.map { it.letter }.toSet().ifEmpty { DEFAULT }
    }
    private val DEFAULT = setOf('c', 'v', 'b', 'n')

    /**
     * The best way to split [typed] into two words at one of [letters], or null. Only when
     * [typed] itself isn't a word and both halves are; single-letter halves only "a" and "I".
     * Prefers the split whose shorter half is longest ("thisnis" -> "this is").
     */
    fun bestSplit(typed: String, letters: Set<Char>, isWord: (String) -> Boolean): String? {
        if (typed.length < 4 || !typed.all { it.isLetter() || it == '\'' }) return null
        if (isWord(typed) || isWord(typed.lowercase())) return null
        if (isStretched(typed)) return null
        var best: String? = null
        var bestScore = -1
        for (i in 1 until typed.length - 1) {
            if (typed[i].lowercaseChar() !in letters) continue
            val left = typed.substring(0, i)
            val right = typed.substring(i + 1)
            // "gona" isn't "go a": a lone letter only starts a pair ("a lot", "i will")
            if (right.length < 2) continue
            if (!okPart(left, isWord) || !okPart(right, isWord)) continue
            val score = minOf(left.length, right.length)
            if (score > bestScore) { bestScore = score; best = "$left $right" }
        }
        return best
    }

    /** "i" can't follow these: "i'm inlove" is "in love", not "I love" with n hit for the space */
    private val BEFORE_IN = setOf("i'm", "im", "is", "are", "was", "were", "be", "been", "being", "am",
        "you're", "youre", "he's", "hes", "she's", "shes", "we're", "they're", "theyre", "fall", "falls",
        "fell", "falling", "fallen", "not", "still")

    /**
     * "inlove" reads as "i love" (n hit instead of space) or "in love" (space left out). Returns
     * the "in ..." reading, or null when [typed] doesn't have both.
     */
    fun inReading(typed: String, isWord: (String) -> Boolean): String? {
        if (typed.length < 5 || !typed.startsWith("in", ignoreCase = true)) return null
        val rest = typed.substring(2)
        if (!rest.all { it.isLetter() } || !(isWord(rest) || isWord(rest.lowercase()))) return null
        return typed.substring(0, 2) + " " + rest
    }

    fun prefersIn(previousWord: String?): Boolean = previousWord?.lowercase() in BEFORE_IN

    /**
     * A letter held for effect ("youuuuu", "ohhhh", "aaaand"), or laughter made of a repeated
     * pair of letters ("hahaha", "AHAHAHAHA", "hehehe", "lololol"): not two words, not a typo.
     */
    fun isStretched(typed: String): Boolean = isHeldLetter(typed) || isLaughter(typed)

    /** Two different letters alternating at least 4 letters long ("hehe", "jkjk", "ahahahaha", "lolol") */
    fun isLaughter(typed: String): Boolean {
        val l = typed.lowercase()
        if (l.length < 4 || !l.all { it.isLetter() } || l[0] == l[1]) return false
        for (i in 2 until l.length) if (l[i] != l[i - 2]) return false
        return true
    }

    private fun isHeldLetter(typed: String): Boolean {
        var run = 1
        for (i in 1 until typed.length) {
            run = if (typed[i].lowercaseChar() == typed[i - 1].lowercaseChar()) run + 1 else 1
            if (run >= 3) return true
        }
        return false
    }

    private fun okPart(w: String, isWord: (String) -> Boolean): Boolean {
        if (w.length == 1) return w.equals("a", true) || w.equals("i", true)
        if (w.first() == '\'' || w.last() == '\'' && !w.endsWith("s'")) return false
        return isWord(w) || isWord(w.lowercase())
    }
}
