package org.futo.inputmethod.latin.tap

import org.futo.inputmethod.latin.common.Constants

/** Small input rules (pure, unit tested), used by the input logic and suggestions. */
object InputRules {
    /** Keys that only switch layouts or open a panel: they don't cancel "undo autocorrect" */
    private val LAYOUT_KEYS = setOf(
        Constants.CODE_SHIFT, Constants.CODE_CAPSLOCK, Constants.CODE_SWITCH_ALPHA_SYMBOL, Constants.CODE_EMOJI,
        Constants.CODE_SYMBOL_SHIFT, Constants.CODE_ALPHA_FROM_EMOJI, Constants.CODE_TO_NUMBER_LAYOUT,
        Constants.CODE_TO_ALT_0_LAYOUT, Constants.CODE_TO_ALT_1_LAYOUT, Constants.CODE_TO_ALT_2_LAYOUT,
        Constants.CODE_TO_ALPHA_0_LAYOUT, Constants.CODE_TO_ALPHA_1_LAYOUT, Constants.CODE_TO_ALPHA_2_LAYOUT,
        Constants.CODE_TO_ALPHA_3_LAYOUT,
    )

    /** Set by the keyboard: true if the action with this index only opens a panel (emoji, clipboard...) */
    @JvmStatic var actionOpensPanel: (Int) -> Boolean = { false }

    /**
     * True if pressing [keyCode] should keep the last autocorrection undoable: switching to
     * symbols/numbers/emoji and back, or opening a panel, doesn't change your text. Inserting an
     * emoji or pasting goes through the text path, which ends the undo as before.
     */
    @JvmStatic
    fun keepsUndo(keyCode: Int): Boolean {
        if (keyCode in LAYOUT_KEYS) return true
        if (keyCode >= Constants.CODE_ACTION_0 && keyCode < Constants.CODE_ACTION_MAX) return actionOpensPanel(keyCode - Constants.CODE_ACTION_0)
        return false
    }

    /**
     * Symbols that start commands and tags: "$wa", "!play", "/ban", ".help", "?help", ";cmd",
     * ">quote", "@name", "#tag", ":emoji:", "%cmd", "&cmd", "+cmd", "=cmd", "~cmd", "^cmd", "|cmd".
     * Not brackets, quotes, '*' or '_' (formatting), '-' or apostrophes: words after those are
     * corrected as usual.
     */
    private const val COMMAND_PREFIXES = "$!/\\.?;>@#:%&+=~^|"

    /** A word starting right after [before] (no space) is a command or tag: don't correct it */
    @JvmStatic
    fun startsCommand(before: Int): Boolean = before > 0 && before < 0x10000 && COMMAND_PREFIXES.indexOf(before.toChar()) >= 0

    /** Words with digits ("2nd", "1080p") and number-only words, ignored as context for predictions */
    @JvmStatic
    fun hasDigit(word: String): Boolean = word.any { it.isDigit() }

    /** The sentence for predictions without number words ("meet at 5 pm" -> "meet at pm") */
    fun withoutNumbers(words: List<String>): List<String> = words.filter { !hasDigit(it) }

    /**
     * Slang protection: a word you've kept as typed at least [MIN_KEPT] times, and kept at least as
     * often as the word autocorrect wants instead, isn't autocorrected ("wtf", "nah", "tryna";
     * but "im" -> "I'm" stays if you accept that more often).
     * Measured on your history: prevents 21% of the autocorrections you undid, would have
     * blocked 0.8% of the ones you kept (mostly ones like "tryna -> try a" that you'd want blocked).
     */
    const val MIN_KEPT = 2

    fun protectSlang(typedCount: Int, correctionCount: Int): Boolean = typedCount >= MIN_KEPT && typedCount >= correctionCount

    // ---- Field-aware behaviour (field types from FieldType) ----
    private val NO_EXTRAS = setOf("search", "url", "email address")
    private val NO_AUTOCORRECT = setOf("url", "email address")

    /** Two-word splitting and the missed-space key rule: not in search, URL or email-address fields */
    @JvmStatic fun allowsSplits(field: String?): Boolean = field !in NO_EXTRAS
    /** Autocorrect at all: not in URL or email-address fields (search keeps normal autocorrect) */
    @JvmStatic fun allowsAutocorrect(field: String?): Boolean = field !in NO_AUTOCORRECT
}
