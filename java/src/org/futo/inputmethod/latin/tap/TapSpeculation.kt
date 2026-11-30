package org.futo.inputmethod.latin.tap

/**
 * Starts the next-letter prediction when a finger *touches* a letter key instead of when it
 * lifts (the letter only goes in on lift). With two thumbs the next finger often lands before
 * the previous one lifts; without this, that tap had no prediction, or the one for the
 * previous letter position.
 *
 * Tracks the word as it will be once the fingers that are down lift ("he" + touching "l" ->
 * "hel"), and reconciles with what really went in. Pure and unit tested; TapPredictor uses it.
 */
class TouchAheadTracker(private val clock: () -> Long = System::currentTimeMillis) {
    companion object {
        /** A touch that hasn't produced its letter after this long is forgotten (held, cancelled...) */
        const val STALE_MS = 1500L
    }

    sealed class Down {
        /** Predict the letter after [prefix] now */
        data class Predict(val sentence: String, val prefix: String) : Down()
        /** A new word starts (space): predict its first letter given [sentence] */
        data class WordStart(val sentence: String) : Down()
        /** Nothing to do (predictions off here, or a key that doesn't type: shift, symbols...) */
        object None : Down()
    }

    enum class Lift {
        /** No touch was predicted ahead: do the usual prediction */
        NORMAL,
        /** The prediction already running is for exactly this word: just add the dictionary's view */
        ATTACH,
        /** Another finger is already down further ahead: its prediction is the one that counts */
        KEEP,
    }

    private data class Base(val sentence: String, val prefix: String)
    private var base: Base? = null
    private data class Ahead(val sentence: String, val prefix: String, val time: Long)

    /** Last 12 words, as the predictor uses them */
    fun sentenceOf(words: String): String =
        InputRules.withoutNumbers(words.split(' ').filter { it.isNotBlank() && it != "<S>" }).takeLast(12).joinToString(" ")
    private val ahead = ArrayList<Ahead>()

    /** Called after each key press is handled: the word so far (null = predictions off here). */
    fun onInput(sentence: String?, prefix: String?): Lift {
        purge()
        if (sentence == null || prefix == null) {
            base = null; ahead.clear(); return Lift.NORMAL
        }
        val p = prefix.lowercase()
        base = Base(sentence, p)
        val i = ahead.indexOfFirst { it.prefix == p }
        // Also the sentence must match (autocorrect may have changed the word before)
        if (i < 0 || !ahead[i].sentence.equals(sentence, ignoreCase = true)) { ahead.clear(); return Lift.NORMAL }
        val wasLast = i == ahead.size - 1
        repeat(i + 1) { ahead.removeAt(0) }
        return if (wasLast) Lift.ATTACH else Lift.KEEP
    }

    /** A finger touched a key that will type [ch] (null: a key that doesn't type a letter). */
    fun onTouch(ch: Char?): Down {
        purge()
        val b = base ?: return Down.None
        if (ch == null) return Down.None
        val last = ahead.lastOrNull()
        val curSentence = last?.sentence ?: b.sentence
        val cur = last?.prefix ?: b.prefix
        if (ch == ' ') {
            // The word being typed joins the sentence
            val sentence = sentenceOf("$curSentence $cur")
            ahead.add(Ahead(sentence, "", clock()))
            return Down.WordStart(sentence)
        }
        if (ch.isDigit()) { ahead.clear(); return Down.None }
        if (!ch.isLetter()) return Down.None
        val next = cur + ch.lowercaseChar()
        ahead.add(Ahead(curSentence, next, clock()))
        return Down.Predict(curSentence, next)
    }

    fun clear() { base = null; ahead.clear() }

    private fun purge() {
        val now = clock()
        ahead.removeAll { now - it.time > STALE_MS }
    }
}
