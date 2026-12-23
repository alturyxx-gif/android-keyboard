package org.futo.inputmethod.latin.tap

import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/**
 * Two words typed as one with mistakes in both: a letter above the space bar instead of the
 * space ("helobthre" -> "hello there"). [MissedSpaceSplit] only handles correctly spelled
 * halves; this corrects each half with the dictionary's spelling engine (nearby keys, and for
 * the second word the corrected first word as context).
 *
 * Choosing: every candidate costs the letters you'd have to change (like an editor would count
 * them) plus a penalty for rare words. A pair also costs 1 for the space typed as a letter.
 * The pair must cost clearly less than the best single word to become the autocorrection, so a
 * misspelled long word ("mannager") is never broken up.
 *
 * Uses only dictionary lookups (a few ms), never the typing model: scoring pairs with it costs
 * ~35 ms each, and the keyboard waits for suggestions when space is pressed.
 */
object FuzzySplit {
    /** What the keyboard provides (the dictionary engine, with your real tap positions). */
    interface Engine {
        /** Spelling suggestions for typed[start, end), best first. */
        fun suggest(start: Int, end: Int, previousWord: String?): List<String>
        fun isWord(word: String): Boolean
        /** True while the whole typed text could still become a dictionary word ("beautif") */
        fun couldContinue(): Boolean = false
        /** Word frequency 0..255 (negative if unknown) */
        fun frequency(word: String): Int
    }

    /** [alternative]: the second-best pair, shown too when the choice is close */
    data class Result(val text: String, val autocorrect: Boolean, val cost: Float, val singleCost: Float,
                      val alternative: String? = null)

    /** Frequency points (0..255) worth one changed letter */
    var FREQ_SCALE = 60f
    /** The space typed as a letter counts as this many changes */
    var SPACE_COST = 1f
    /** The pair must be this much cheaper than the best single word to autocorrect */
    var AUTO_MARGIN = 0.5f
    /** Offered as a suggestion while not more than this much worse than the best single word */
    var OFFER_SLACK = 1.5f
    /** Not autocorrected when the second-best pair is within this cost (a close call: both shown) */
    var CLOSE_CALL = 1f

    /** Prefer a reading with no letters changed when it costs at most this much more */
    var PREFER_CLEAN = true
    var CLEAN_SLACK = 1.25f
    /** ...and both its words are at least this common */
    var EXACT_PAIR_FREQUENCY = 100

    private const val CANDIDATES = 6
    /** Cost per place down the engine's list of suggestions */
    var RANK_COST = 0.25f

    /** Up to this many words in one typed piece ("imbgoingbto" -> "I'm going to") */
    const val MAX_WORDS = 4

    private class Seg(val words: List<String>, val cost: Float, val edits: Float)

    /** Dictionary searches allowed per key press (each takes a few ms); the cheapest readings come first */
    var MAX_SEARCHES = 24

    /** Searches made by the last [find] (for the timings overlay and tests) */
    @Volatile var lastSearches = 0
        private set

    /** Per-call search state: results by piece, and how many searches were made */
    private class Searches(val engine: Engine, val lower: String) {
        val cache = HashMap<String, List<Pair<String, Float>>>()
        var count = 0
    }

    /**
     * [singleSuggestions]: the keyboard's own suggestions for the whole word, if it already
     * searched (saves repeating that search).
     */
    fun find(typed: String, letters: Set<Char>, engine: Engine, previousWord: String?,
             singleSuggestions: List<String>? = null): Result? {
        lastSearches = 0
        if (typed.length < 5 || !typed.all { it.isLetter() || it == '\'' }) return null
        if (engine.isWord(typed) || engine.isWord(typed.lowercase())) return null
        if (MissedSpaceSplit.isStretched(typed)) return null
        val lower = typed.lowercase()

        // All ways to read the text as 2..MAX_WORDS words, keeping the two cheapest distinct ones
        val found = ArrayList<Seg>()
        // While you're still in the middle of a real word, don't look for left-out spaces (it would
        // run on almost every key press); it's checked once the letters stop matching any word
        val stillTyping = engine.couldContinue()
        val omissionAllowed = ALLOW_MISSING_SPACE && !stillTyping
        val searches = Searches(engine, lower)
        segment(lower, 0, previousWord, MAX_WORDS - 1, letters, searches, found, emptyList(), 0f, 0f, !omissionAllowed)
        lastSearches = searches.count
        val ranked = found.filter { it.words.size >= 2 }.sortedBy { it.cost }.distinctBy { it.words.joinToString(" ") }
        val cheapest = ranked.firstOrNull() ?: return null
        // Exactly the letters you typed ("icecream" -> "ice cream") before a reading that changes
        // some ("ice team", "I scream"), unless it costs much more
        fun isClean(s: Seg) = s.edits - (s.words.size - 1) <= 0f &&
            s.words.all { w -> w.length == 1 || engine.frequency(w) >= CLEAN_PAIR_FREQUENCY }
        // (only the space is missing, and no short pieces: those fit almost any text)
        fun isExact(s: Seg) = isClean(s) && s.words.all { it.length >= 3 && engine.frequency(it) >= EXACT_PAIR_FREQUENCY } && s.words.joinToString("").equals(lower, true)
        val exact = if (PREFER_CLEAN && !isExact(cheapest))
            ranked.firstOrNull { it.words.size == 2 && it.cost <= cheapest.cost + CLEAN_SLACK && isExact(it) } else null
        val best = exact ?: cheapest
        // Too far from what was typed to be a believable fix
        if (best.edits > maxEdits(typed.length) + (best.words.size - 2)) return null
        // Letters you haven't typed yet ("autocorr" -> "autocorrect") aren't mistakes
        val singleList = singleSuggestions ?: engine.suggest(0, typed.length, previousWord).also { lastSearches = searches.count + 1 }
        val singleBest = ranked(engine, lower, singleList, completion = true).firstOrNull()
        val single = singleBest?.second ?: Float.MAX_VALUE
        if (best.cost > single + OFFER_SLACK) return null
        // An exact reading only competes with other exact ones
        val second = if (exact != null) ranked.firstOrNull { it !== exact && isExact(it) } else ranked.getOrNull(1)
        val close = second != null && second.cost - best.cost < CLOSE_CALL
        val alt = second?.takeIf { close && it.cost <= single + OFFER_SLACK }?.let { matchCase(typed, it.words.joinToString(" ")) }
        // Two real, common words with no letter changed ("deepdive" -> "deep dive") beat one word
        // that needs two or more letters changed ("deprive")
        val clean = isClean(best)
        val singleEdits = singleBest?.let { completionDistance(lower, it.first.lowercase()) } ?: Float.MAX_VALUE
        val beatsSingle = best.cost + AUTO_MARGIN <= single || (clean && singleEdits >= 2f)
        // Still the start of a real word ("autocorr"): offered, never applied, and never ahead of it
        return Result(matchCase(typed, best.words.joinToString(" ")), beatsSingle && !close && !stillTyping,
            best.cost, single, alt)
    }

    /**
     * Reads lower[start..] as one word, or as a word + a space typed as a letter + the rest
     * (up to [splitsLeft] more times). Each word's candidates come from the engine, with the
     * previous corrected word as context.
     */
    private fun segment(lower: String, start: Int, prev: String?, splitsLeft: Int, letters: Set<Char>, st: Searches,
                        out: MutableList<Seg>, words: List<String>, cost: Float, edits: Float, omissionUsed: Boolean = false) {
        val engine = st.engine
        // Each piece of the text is searched once, with the best reading before it as context
        // (the readings are tried best first); searching it again for every other reading before
        // it made 6 searches per key press on average, up to 34. Past the budget, nothing new.
        fun options(s: Int, e: Int, p: String?, n: Int): List<Pair<String, Float>> {
            val key = "$s:$e"
            st.cache[key]?.let { return it.take(n) }
            if (st.count >= MAX_SEARCHES) return emptyList()
            st.count++
            val r = ranked(engine, lower.substring(s, e), engine.suggest(s, e, p))
            st.cache[key] = r
            return r.take(n)
        }
        // The rest as one last word (only when it's not the whole text: that's the single-word case)
        if (start > 0 && lower.length - start >= 2) {
            options(start, lower.length, prev, 1).firstOrNull()?.let { (w, c) ->
                out.add(Seg(words + w, cost + c, edits + editDistance(lower.substring(start), w.lowercase())))
            }
        }
        if (splitsLeft <= 0) return
        for (i in start + 1 until lower.length - 2) {
            if (lower[i] !in letters) continue
            val piece = lower.substring(start, i)
            if (piece.length < 2 && piece != "a" && piece != "i") continue
            // A few corrections for this word (more for the first, where there's least context)
            for ((w, c) in options(start, i, prev, if (start == 0) 3 else 2)) {
                segment(lower, i + 1, w, splitsLeft - 1, letters, st, out,
                    words + w, cost + c + SPACE_COST, edits + editDistance(piece, w.lowercase()) + 1, omissionUsed)
            }
        }
        // At most one left-out space per typed piece (keeps it fast)
        if (!ALLOW_MISSING_SPACE || omissionUsed) return
        // Space left out entirely ("iwill", "alsoimma"): only where one side is already a real word,
        // which keeps it to a few dictionary lookups
        for (i in start + 1 until lower.length - 1) {
            val piece = lower.substring(start, i)
            if (piece.length < 2 && piece != "a" && piece != "i") continue
            if (lower.length - i < 2) continue
            val pieceIsWord = engine.isWord(piece) || (piece == "i")
            if (!pieceIsWord && !engine.isWord(lower.substring(i))) continue
            for ((w, c) in options(start, i, prev, if (pieceIsWord) 1 else 2)) {
                segment(lower, i, w, splitsLeft - 1, letters, st, out,
                    words + w, cost + c + MISSING_SPACE_COST, edits + editDistance(piece, w.lowercase()) + 1, true)
            }
        }
    }

    /** Also split where the space was left out entirely (not typed as a letter) */
    var ALLOW_MISSING_SPACE = true
    /** A left-out space counts as this many changes */
    var MISSING_SPACE_COST = 1.5f

    /** Letters you may get wrong in a two-word typo, including the space */
    fun maxEdits(length: Int) = 1 + ceil(length / 4.0).toInt()

    /** Candidates for one typed piece, cheapest first: (word, cost) */
    /** Edit distance, with letters added after everything typed counting 0 (a word not finished yet) */
    fun completionDistance(typed: String, word: String): Float =
        if (typed.length >= 3 && word.length > typed.length && word.startsWith(typed)) 0f else editDistance(typed, word)

    /** Words in a no-changes two-word reading must be at least this common (0..255) */
    var CLEAN_PAIR_FREQUENCY = 50

    private fun ranked(engine: Engine, typedPart: String, suggestions: List<String>, completion: Boolean = false): List<Pair<String, Float>> {
        if (typedPart.length == 1) return listOf((if (typedPart == "i") "I" else typedPart) to 0f)
        val pool = LinkedHashSet<String>()
        suggestions.asSequence()
            // ordinary words only: no names or abbreviations ("Mon", "kg"), no multi-word entries
            .filter { w -> w.none { it == ' ' || it == '-' } && (w == "I" || w.startsWith("I'") || w.first().isLowerCase()) }
            .filter { w -> w.length >= 2 || w == "a" || w == "I" }
            .take(CANDIDATES).forEach { pool.add(it) }
        if (engine.isWord(typedPart)) pool.add(typedPart)
        // Rarity penalty (like -log probability): a common word costs ~0, a rare one up to 255/scale.
        // A pair pays it for both words, so two common short words don't beat one longer word.
        // The engine's own order (it knows which keys are next to each other) adds a little.
        return pool.mapIndexed { rank, w ->
            val edits = if (completion) completionDistance(typedPart, w.lowercase()) else editDistance(typedPart, w.lowercase())
            // Fixing a 2-letter piece changes half of it: weak evidence ("spacebar" is "space
            // bar", not "space at" with "ar" fixed)
            val short = if (typedPart.length <= 2 && edits >= 1f) SHORT_FIX_COST else 0f
            w to (edits + short + (255 - max(0, engine.frequency(w)).coerceAtMost(255)) / FREQ_SCALE +
                    rank * RANK_COST)
        }.sortedBy { it.second }
    }

    /** Extra cost for correcting a piece of 1-2 typed letters */
    var SHORT_FIX_COST = 1f

    /** Adding or leaving out an apostrophe ("im" for "I'm") is a very common, cheap slip */
    const val APOSTROPHE_COST = 0.2f

    /** Changes needed to turn [a] into [b]: insert, delete, replace, or swap two neighbours */
    fun editDistance(a: String, b: String): Float {
        fun indel(ch: Char) = if (ch == '\'') APOSTROPHE_COST else 1f
        val d = Array(a.length + 1) { FloatArray(b.length + 1) }
        for (i in 1..a.length) d[i][0] = d[i - 1][0] + indel(a[i - 1])
        for (j in 1..b.length) d[0][j] = d[0][j - 1] + indel(b[j - 1])
        for (i in 1..a.length) for (j in 1..b.length) {
            val c = if (a[i - 1] == b[j - 1]) 0f else 1f
            var v = min(min(d[i - 1][j] + indel(a[i - 1]), d[i][j - 1] + indel(b[j - 1])), d[i - 1][j - 1] + c)
            if (i > 1 && j > 1 && a[i - 1] == b[j - 2] && a[i - 2] == b[j - 1]) v = min(v, d[i - 2][j - 2] + 1f)
            d[i][j] = v
        }
        return d[a.length][b.length]
    }

    /** "Helobthre" -> "Hello there" (only the first letter's case is carried over) */
    private fun matchCase(typed: String, out: String): String =
        if (typed.first().isUpperCase()) out.replaceFirstChar { it.uppercaseChar() } else out
}
