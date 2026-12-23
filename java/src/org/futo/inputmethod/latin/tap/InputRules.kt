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

    /** Words kept this often aren't autocorrected, however common the correction is (see [keptByHabit]) */
    const val MIN_HABIT = 5

    /**
     * You've kept this exact word [typedCount] times and let autocorrect change it at most half as
     * often ([correctedCount]). [protectSlang] compares with how common the correction is, so "abt"
     * (kept 13 times) still became "any" (typed 18 times).
     */
    fun keptByHabit(typedCount: Int, correctedCount: Int): Boolean =
        typedCount >= MIN_HABIT && typedCount >= 2 * correctedCount

    /**
     * A real word changed into quite a different one ("goodnight" -> "goodbye", "liar" -> "list"):
     * not a typo fix. Finishing the word ("chick" -> "chicken") and apostrophes don't count.
     */
    fun isDifferentRealWord(typed: String, correction: String, isWord: (String) -> Boolean): Boolean {
        val t = typed.lowercase().replace("'", ""); val c = correction.lowercase().replace("'", "")
        if (t.length < 4 || ' ' in c || c.startsWith(t)) return false
        return FuzzySplit.editDistance(t, c) >= 2f && (isWord(typed) || isWord(typed.lowercase()))
    }

    /**
     * Chat abbreviations: never autocorrected, even the first time (slang protection only starts
     * after you've kept a word twice). From your undone autocorrections: lmk -> lol, omw -> one,
     * jk -> ik, gn -> yk, iykyk -> you.
     */
    val CHAT_ABBREVIATIONS: Set<String> = setOf(
        "lmk", "omw", "jk", "gn", "gm", "iykyk", "idk", "idc", "ngl", "fr", "frfr", "tbh", "wyd", "wbu", "hbu",
        "hmu", "ily", "ilysm", "smh", "imo", "imho", "btw", "nvm", "brb", "ttyl", "irl", "ikr", "ofc", "istg",
        "tmr", "tmrw", "rn", "ty", "tysm", "np", "yw", "lol", "lmao", "lmfao", "rofl", "bc", "cuz", "pls", "plz",
        "thx", "tho", "dm", "dms", "fyi", "asap", "ong", "bruh", "kk", "ik", "yk", "wtf", "wth", "omg", "ttys",
        "gtg", "g2g", "afaik", "tbf", "ftw", "fomo", "rip", "atm", "sus", "nah", "ye", "yea", "ya",
        "ykw", "wdym", "wym", "hbd", "nm", "tf", "wya", "hru", "ppl", "pfp", "bff", "bffs", "irl", "lwk",
        "rq", "fsr", "stfu", "wtv", "oml", "smth", "idrc", "tyvm", "abt", "mhm",
    )

    fun isChatAbbreviation(word: String): Boolean = word.lowercase() in CHAT_ABBREVIATIONS

    /**
     * Mixed capitals you typed on purpose: never autocorrected ("IEMs" became "IEMS").
     *  - lowercase then a capital at the 2nd letter: iPhone, eBay
     *  - capitals then lowercase: IEMs, PCs
     *  - lowercase then 2+ capitals: macOS
     *  - camel case with a capital at the start: YouTube, McDonald, PlayStation
     * A lone capital inside a lowercase word is a stray shift ("crZy"): corrected as usual.
     */
    private val MIXED_CASE_PATTERNS = listOf(
        Regex("^[a-z][A-Z][A-Za-z]*$"),
        Regex("^[A-Z]{2,}[a-z]+$"),
        Regex("^[a-z]+[A-Z]{2,}$"),
        Regex("^[A-Z][a-z]+(?:[A-Z][a-z]+)+$"),
    )

    fun isMixedCase(typed: String): Boolean {
        val letters = typed.filter { it.isLetter() }
        if (letters.length < 2 || letters.length != typed.replace("'", "").length) return false
        return MIXED_CASE_PATTERNS.any { it.matches(letters) }
    }

    /**
     * A short word with its last letter doubled for effect ("noo", "yoo", "heyy", "okk"): kept as
     * typed when it isn't a word itself but is one without the extra letter. Up to 4 letters, so
     * a slip at the end of a longer word ("comee") is still corrected. 3+ repeats: see isStretched.
     */
    fun isEmphasisDouble(typed: String, isWord: (String) -> Boolean): Boolean {
        if (typed.length !in 3..4 || !typed.all { it.isLetter() }) return false
        val l = typed.lowercase()
        if (l[l.length - 1] != l[l.length - 2]) return false
        if (isWord(typed) || isWord(l)) return false
        val shorter = l.dropLast(1)
        return isWord(shorter) || isChatAbbreviation(shorter)
    }

    /**
     * A two-word suggestion ending in a lone letter ("gona" -> "go a"): never right as a fix.
     * "I" can end one ("can I").
     */
    fun endsWithLoneLetter(suggestion: String): Boolean {
        val parts = suggestion.trim().split(' ')
        if (parts.size < 2) return false
        val last = parts.last()
        return last.length == 1 && last != "I"
    }

    // ---- Field-aware behaviour (field types from FieldType) ----
    private val NO_EXTRAS = setOf("search", "url", "email address")
    private val NO_AUTOCORRECT = setOf("url", "email address")

    /** Two-word splitting and the missed-space key rule: not in search, URL or email-address fields */
    @JvmStatic fun allowsSplits(field: String?): Boolean = field !in NO_EXTRAS
    /** Autocorrect at all: not in URL or email-address fields (search keeps normal autocorrect) */
    @JvmStatic fun allowsAutocorrect(field: String?): Boolean = field !in NO_AUTOCORRECT
}
