package org.futo.inputmethod.latin.tap

import org.futo.inputmethod.keyboard.Keyboard

/**
 * "howd" -> "how'd": the typed letters plus an apostrophe make a dictionary word. That's the
 * fix, whatever the typing model thinks is more common ("how's" changes a letter you typed).
 * Only when what was typed isn't a word itself ("hows", "ill", "were" stay as they are).
 */
object ApostropheFix {
    /** The best word made by adding one apostrophe to [typed], or null */
    fun find(typed: String, isWord: (String) -> Boolean, frequency: (String) -> Int): String? {
        if (typed.length < 2 || !typed.all { it.isLetter() }) return null
        var best: String? = null
        var bestFreq = Int.MIN_VALUE
        for (i in 1 until typed.length) {
            val lower = (typed.substring(0, i) + "'" + typed.substring(i)).lowercase()
            // "im" -> "I'm", "id" -> "I'd": the dictionary has these with a capital I
            val forms = if (lower.startsWith("i'")) listOf("I" + lower.substring(1)) else listOf(lower)
            for (f in forms) {
                if (!isWord(f)) continue
                val freq = frequency(f)
                if (freq > bestFreq) { bestFreq = freq; best = f }
            }
        }
        val w = best ?: return null
        return if (typed.first().isUpperCase() && w.first().isLowerCase()) w.replaceFirstChar { it.uppercaseChar() } else w
    }
}

/**
 * "deepd8ve" -> "deep dive": with the number row, a thumb aimed at a top-row letter can land on
 * the digit right above it. A digit between letters is read as the letter key below it (only
 * internally, to find the correction); if that gives a word, or two words with a left-out
 * space, that's the correction. Applied by autocorrect, undone by backspace like any other.
 */
object NumberRowSlip {
    private val DEFAULT = mapOf('1' to 'q', '2' to 'w', '3' to 'e', '4' to 'r', '5' to 't',
        '6' to 'y', '7' to 'u', '8' to 'i', '9' to 'o', '0' to 'p')

    /** Two-word readings: each word at least this common (0..255) */
    var MIN_SPLIT_FREQUENCY = 50

    private var cachedKeyboard: Keyboard? = null
    private var cachedMap: Map<Char, Char> = DEFAULT

    /** Digit -> the letter key right under it on [keyboard] (QWERTY's 1->q ... 0->p without a number row) */
    fun lettersBelow(keyboard: Keyboard?): Map<Char, Char> = synchronized(this) {
        if (keyboard == null) return DEFAULT
        if (keyboard === cachedKeyboard) return cachedMap
        val digits = keyboard.sortedKeys.filter { it.code in '0'.code..'9'.code }
            .distinctBy { it.code }.map { it.code.toChar() to (it.x + it.width / 2f) }
        val letters = TapKeyResolver.lettersOf(keyboard)
        cachedMap = if (digits.size < 10 || letters.size < 20) DEFAULT else {
            val topY = letters.minOf { it.top }
            val top = letters.filter { it.top == topY }.map { it.letter to (it.left + it.w / 2f) }
            below(digits, top)
        }
        cachedKeyboard = keyboard
        return cachedMap
    }

    /** For each digit (with its key's centre x), the top-row letter whose centre is nearest */
    fun below(digits: List<Pair<Char, Float>>, topRow: List<Pair<Char, Float>>): Map<Char, Char> {
        if (topRow.isEmpty()) return DEFAULT
        return digits.associate { (d, x) -> d to topRow.minByOrNull { kotlin.math.abs(it.second - x) }!!.first }
    }

    /** A digit with letters before and after it ("deepd8ve", "h3llo"; not "b4", "covid19", "2nd") */
    fun applies(typed: String): Boolean =
        typed.length >= 3 && typed.first().isLetter() && typed.last().isLetter() &&
            typed.any { it.isDigit() } && typed.all { it.isLetterOrDigit() || it == '\'' }

    /** [typed] with its digits read as the letters below them */
    fun read(typed: String, map: Map<Char, Char>): String? {
        if (!applies(typed)) return null
        val sb = StringBuilder()
        for (c in typed) sb.append(if (c.isDigit()) (map[c] ?: return null) else c)
        return sb.toString()
    }

    /** The correction for [typed], or null: the letter reading as one word, or as two common words */
    fun correction(typed: String, map: Map<Char, Char>, isWord: (String) -> Boolean, frequency: (String) -> Int): String? {
        val r = read(typed, map) ?: return null
        if (isWord(r) || isWord(r.lowercase())) return r
        ApostropheFix.find(r, isWord, frequency)?.let { return it }
        var best: String? = null
        var bestScore = -1
        for (i in 1 until r.length) {
            val a = r.substring(0, i); val b = r.substring(i)
            if (!wordOk(a, isWord, frequency) || !wordOk(b, isWord, frequency)) continue
            val score = minOf(freqOf(a, frequency), freqOf(b, frequency))
            if (score > bestScore) { bestScore = score; best = "$a $b" }
        }
        return best
    }

    private fun freqOf(w: String, frequency: (String) -> Int) =
        if (w.length == 1) 255 else maxOf(frequency(w), frequency(w.lowercase()))

    private fun wordOk(w: String, isWord: (String) -> Boolean, frequency: (String) -> Int): Boolean {
        if (w.length == 1) return w.equals("a", true) || w.equals("i", true)
        return (isWord(w) || isWord(w.lowercase())) && freqOf(w, frequency) >= MIN_SPLIT_FREQUENCY
    }
}
