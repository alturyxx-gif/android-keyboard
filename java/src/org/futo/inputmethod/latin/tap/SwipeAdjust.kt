package org.futo.inputmethod.latin.tap

import kotlin.math.exp

/**
 * Two adjustments to swipe typing (pure, unit tested; SwipeDecoderDictionary uses them):
 *
 * 1. Your touch model on swipes: taps teach the keyboard where you really land on each key
 *    (e.g. a bit low and right of "e"). The swipe path is shifted back by that drift, blended
 *    smoothly between nearby keys, before the swipe engine reads it.
 *
 * 2. Sentence starts: the swipe engine's context model only runs when there are words before
 *    the swipe, and it never sees punctuation. At the start of a message or after ". ! ?" it
 *    ranked by shape and word frequency alone, so an "if" swipe came out as "of" (the far more
 *    common word). There, the keyboard's main typing model (which knows a sentence is starting)
 *    re-scores the swipe engine's top candidates.
 */
object SwipeAdjust {
    // ---- 1. touch model ----

    /** Per-key drift (dx, dy) in pixels for [keys], from the touch model's offsets in key sizes */
    fun drifts(keys: List<LetterKey>, offset: (Char) -> FloatArray): List<Triple<LetterKey, Float, Float>> =
        keys.mapNotNull { k ->
            val o = offset(k.letter)
            if (o[0] == 0f && o[1] == 0f) null else Triple(k, o[0] * k.w, o[1] * k.h)
        }

    /**
     * The drift at (x, y): nearby keys' drifts weighted by distance (a key width apart counts
     * about half). Keys without enough taps count as no drift, so it fades out there.
     */
    fun driftAt(x: Float, y: Float, keys: List<LetterKey>, drifts: List<Triple<LetterKey, Float, Float>>): Pair<Float, Float> {
        if (drifts.isEmpty() || keys.isEmpty()) return 0f to 0f
        val byLetter = drifts.associateBy { it.first.letter }
        var sw = 0f; var sx = 0f; var sy = 0f
        for (k in keys) {
            val dx = (x - k.cx) / k.w; val dy = (y - k.cy) / k.h
            val w = exp(-0.7f * (dx * dx + dy * dy))
            sw += w
            byLetter[k.letter]?.let { sx += w * it.second; sy += w * it.third }
        }
        if (sw <= 0f) return 0f to 0f
        return sx / sw to sy / sw
    }

    /** [xs], [ys] (pixels) shifted back by the drift at each point */
    fun correct(xs: IntArray, ys: IntArray, n: Int, keys: List<LetterKey>, drifts: List<Triple<LetterKey, Float, Float>>): Pair<IntArray, IntArray> {
        val ox = IntArray(n); val oy = IntArray(n)
        for (i in 0 until n) {
            val (dx, dy) = driftAt(xs[i].toFloat(), ys[i].toFloat(), keys, drifts)
            ox[i] = Math.round(xs[i] - dx); oy[i] = Math.round(ys[i] - dy)
        }
        return ox to oy
    }

    // ---- 2. sentence starts ----

    /** The text before the cursor (last line) is empty or ends a sentence ("Hello there. ") */
    fun isSentenceStart(textBefore: String): Boolean {
        val t = textBefore.substringAfterLast('\n').trimEnd()
        if (t.isEmpty()) return true
        val last = t.trimEnd('"', '\'', ')', ']', '”', '’').lastOrNull() ?: return true
        return last == '.' || last == '!' || last == '?'
    }

    /**
     * How much the typing model's opinion counts (its log-probabilities, on the swipe engine's
     * score scale). Tuned on your 1,406 recorded swipes replayed on the desktop engine:
     *  - sentence starts (410): 0 -> 77.6% right, 0.5 -> 82.7% (30 fixed, 9 broken), 1.5 -> 81.0%
     *  - mid-sentence (993, where the engine's own context model already runs): 0 -> 83.9%,
     *    0.25 -> 85.1% (21 fixed, 9 broken), 1.0 -> 83.9%
     */
    const val SENTENCE_START_WEIGHT = 0.5f
    const val MID_SENTENCE_WEIGHT = 0.25f
    /** A candidate the typing model couldn't score counts as this much below the best */
    const val UNSCORED = 8f

    /**
     * [scores]: the swipe engine's scores (higher = better); [lm]: the typing model's
     * log-probability of each candidate starting the sentence. Returns the new scores.
     */
    fun rerank(scores: FloatArray, lm: FloatArray, weight: Float = SENTENCE_START_WEIGHT): FloatArray {
        if (scores.size != lm.size || scores.isEmpty()) return scores
        val best = lm.filter { it.isFinite() }.maxOrNull() ?: return scores
        return FloatArray(scores.size) { i ->
            val rel = if (lm[i].isFinite()) lm[i] - best else -UNSCORED
            scores[i] + weight * rel
        }
    }

    /**
     * Words you've typed before: + [PERSONAL_WEIGHT] * ln(1 + times kept). Tuned on your 1,727
     * replayed swipes with 8 candidates: 84.3% -> 84.9% right (0.5 and 1.0 did worse).
     */
    const val PERSONAL_WEIGHT = 0.25f

    fun withPersonalBoost(scores: FloatArray, counts: List<Int>): FloatArray {
        if (counts.size != scores.size) return scores
        return FloatArray(scores.size) { i -> scores[i] + PERSONAL_WEIGHT * kotlin.math.ln(1f + counts[i].coerceAtLeast(0)) }
    }

    /** How the word would be written starting a sentence ("if" -> "If"), for the typing model */
    fun sentenceForm(word: String): String = word.replaceFirstChar { it.uppercaseChar() }

    /** Mid-sentence: as it is, except "i" and its contractions, which the model knows as "I" */
    fun midForm(word: String): String =
        if (word == "i" || word.startsWith("i'")) "I" + word.substring(1) else word
}
