package org.futo.inputmethod.latin.tap

/**
 * Suggestions follow how you're typing, whatever case a word was saved in:
 *  - caps lock on (or the word typed in capitals): FULL CAPS ("DON'T", "I'VE")
 *  - first letter shifted (by you, or automatically at the start of a sentence): First capital
 *  - lowercase with automatic capitals turned off: all lowercase ("i've", "pakistan")
 *  - lowercase with automatic capitals on: as the dictionary has it ("I've", "Pakistan"), but a
 *    word only saved in capitals because you typed it that way ("DONT") is shown lowercase
 *
 * Words typed in capitals are saved (word memory, learned words, training data) in normal case,
 * so "DONT" typed once doesn't come back as "DONT" when you type "dont".
 */
object CaseRules {
    enum class Style { UPPER, CAPITALIZED, LOWER, NORMAL }

    /** Two or more letters, all capitals ("DONT", "OK"; not "I", "McDonald") */
    fun isAllCaps(w: String): Boolean {
        var letters = 0
        for (c in w) if (c.isLetter()) { if (!c.isUpperCase()) return false; letters++ }
        return letters >= 2
    }

    /**
     * [typed]: the word so far ("" for next-word predictions). [capsLocked]: caps lock is on.
     * [shifted]: shift is on for the next letter (only matters before typing). [autoCap]: the
     * "capitalize the first letter of sentences" setting.
     */
    fun style(typed: String, capsLocked: Boolean, shifted: Boolean, autoCap: Boolean): Style {
        if (capsLocked) return Style.UPPER
        if (typed.isNotEmpty()) {
            if (isAllCaps(typed)) return Style.UPPER
            val first = typed.firstOrNull { it.isLetter() } ?: return Style.NORMAL
            if (first.isUpperCase()) return Style.CAPITALIZED
            return if (autoCap) Style.NORMAL else Style.LOWER
        }
        if (shifted) return Style.CAPITALIZED
        return if (autoCap) Style.NORMAL else Style.LOWER
    }

    /** [word] shown in [style]. [isKnownCaps]: the dictionary itself has it in capitals ("NASA") */
    fun apply(word: String, style: Style, isKnownCaps: (String) -> Boolean): String = when (style) {
        Style.UPPER -> word.uppercase()
        Style.LOWER -> word.lowercase()
        Style.CAPITALIZED -> normal(word, isKnownCaps).replaceFirstChar { it.uppercaseChar() }
        Style.NORMAL -> normal(word, isKnownCaps)
    }

    private fun normal(word: String, isKnownCaps: (String) -> Boolean) =
        if (isAllCaps(word) && !isKnownCaps(word)) word.lowercase() else word

    /** How a word you typed is saved: capitals only if the dictionary has it that way */
    fun forSaving(word: String, isKnownCaps: (String) -> Boolean): String = normal(word, isKnownCaps)

    /** A line of training text: words typed in capitals in normal case ("I SAID NO" -> "i said no") */
    fun lineForTraining(line: String): String =
        line.split(' ').joinToString(" ") { if (isAllCaps(it)) it.lowercase() else it }
}
