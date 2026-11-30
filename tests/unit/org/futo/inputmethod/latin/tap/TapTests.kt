package org.futo.inputmethod.latin.tap

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/** QWERTY with 100x150 px keys (like a phone keyboard in key-detection pixels). */
private fun qwerty(): KeyBoxes {
    val rows = listOf("qwertyuiop", "asdfghjkl", "zxcvbnm")
    val offs = listOf(0, 50, 150)
    val letters = StringBuilder(); val x = ArrayList<Int>(); val y = ArrayList<Int>()
    rows.forEachIndexed { r, row -> row.forEachIndexed { i, c -> letters.append(c); x.add(offs[r] + i * 100); y.add(r * 150) } }
    return KeyBoxes(1000, 450, letters.toString(), x, y, List(x.size) { 100 }, List(x.size) { 150 })
}
private val KB = qwerty()
private val KEYS = LetterKey.fromBoxes(KB)
private fun centre(c: Char) = KB.centre(KB.index(c))
private fun probs(vararg pairs: Pair<Char, Float>): FloatArray {
    val p = FloatArray(26) { 0.01f }
    pairs.forEach { (c, v) -> p[c - 'a'] = v }
    val s = p.sum(); for (i in p.indices) p[i] /= s
    return p
}

class TapDecisionTest {
    private val params = TapDecision.Params(strength = 1.0f)

    @Test fun centreTapNeverChangesEvenWithStrongPrediction() {
        val (cx, cy) = centre('e')
        val r = TapDecision.contextRule(KEYS, cx + 10, cy + 10, probs('r' to 0.95f), null, params)!!
        assertEquals('e', r.letter); assertFalse(r.changed)
    }

    @Test fun edgeTapGoesToLikelyNeighbour() {
        val (cx, cy) = centre('e')
        // 45 px right of e's centre: on e, near the e|r edge
        val r = TapDecision.contextRule(KEYS, cx + 45, cy, probs('r' to 0.9f), null, params)!!
        assertEquals('r', r.letter); assertTrue(r.changed); assertEquals('e', r.underFinger)
    }

    @Test fun flatPredictionLeavesEdgeTapAlone() {
        val (cx, cy) = centre('e')
        val flat = FloatArray(26) { 1f / 26 }
        assertEquals('e', TapDecision.contextRule(KEYS, cx + 45, cy, flat, null, params)!!.letter)
    }

    @Test fun neverJumpsToAFarKey() {
        val (cx, cy) = centre('q')
        // Even if 'p' is almost certain, a tap at q's edge can't become p
        val r = TapDecision.contextRule(KEYS, cx + 45, cy, probs('p' to 0.99f), null, params)!!
        assertTrue(r.letter == 'q' || r.letter == 'w')
    }

    @Test fun tapsInTheOuterMarginAreNotMoved() {
        val (lx, ly) = centre('l')
        // Well to the right of l (outside every letter key): never moved to p, even if p is likely
        val r = TapDecision.contextRule(KEYS, lx + 120, ly, probs('p' to 0.95f), null, params)!!
        assertEquals('l', r.letter); assertFalse(r.changed)
    }

    @Test fun tapsInTheGapBetweenRowsCanStillBeMoved() {
        val (ex, ey) = centre('e')
        // Just below e, in a small gap (inside 0.15 key): allowed to go to the likely letter
        val keys = KEYS.map { if (it.letter in "asdfghjkl") it.copy(top = it.top + 10) else it }
        val r = TapDecision.contextRule(keys, ex + 40, ey + 80, probs('r' to 0.95f), null, params)!!
        assertEquals('r', r.letter)
    }

    @Test fun strengthZeroIsTouchOnly() {
        val (cx, cy) = centre('e')
        val r = TapDecision.contextRule(KEYS, cx + 45, cy, probs('r' to 0.9f), null, TapDecision.Params(strength = 0f))!!
        assertEquals('e', r.letter)
    }

    @Test fun futoRuleBoostsValidLettersNearEdge() {
        val (cx, cy) = centre('r')
        // On t, 20 px from the r|t edge: FUTO's boost gives r if only r is valid
        assertEquals('r', TapDecision.futoRule(KEYS, cx + 70, cy, setOf('r')))
        assertEquals('t', TapDecision.futoRule(KEYS, cx + 70, cy, null))
    }
}

/** Space bar below the bottom row, under x c v b n (x 250..750). */
private val SPACE = LetterKey(' ', 250f, 450f, 500f, 150f)
private fun finished(end: Float, vararg pairs: Pair<Char, Float>): FloatArray {
    val letters = probs(*pairs)
    val out = FloatArray(27)
    for (i in 0 until 26) out[i] = letters[i] * (1 - end)
    out[26] = end
    return out
}

class MissedSpaceTest {
    private val params = TapDecision.Params(strength = 1.0f)

    @Test fun lowerEdgeOfBottomRowBecomesSpaceWhenWordIsFinished() {
        val (vx, vy) = centre('v')
        val r = TapDecision.contextRule(KEYS, vx, vy + 60, finished(0.95f), null, params, SPACE)!!
        assertEquals(' ', r.letter); assertTrue(r.changed)
    }

    @Test fun worksWithRowGapAndATallSpaceBar() {
        // 20 px gap below the bottom row and a 200 px tall space bar (like a real phone keyboard)
        val tall = LetterKey(' ', 250f, 470f, 500f, 200f)
        val (vx, vy) = centre('v')
        val r = TapDecision.contextRule(KEYS, vx, vy + 62, finished(0.9f), null, params, tall)!!
        assertEquals(' ', r.letter)
    }

    @Test fun staysALetterWhenTheWordIsNotFinished() {
        val (vx, vy) = centre('v')
        assertEquals('v', TapDecision.contextRule(KEYS, vx, vy + 60, finished(0.2f), null, params, SPACE)!!.letter)
    }

    @Test fun middleOfTheKeyIsNeverSpace() {
        val (vx, vy) = centre('v')
        assertEquals('v', TapDecision.contextRule(KEYS, vx, vy + 10, finished(0.99f), null, params, SPACE)!!.letter)
    }

    @Test fun upperEdgeAndOtherRowsAreNeverSpace() {
        val (vx, vy) = centre('v')
        assertTrue(TapDecision.contextRule(KEYS, vx, vy - 60, finished(0.99f), null, params, SPACE)!!.letter != ' ')
        val (fx, fy) = centre('f')
        assertTrue(TapDecision.contextRule(KEYS, fx, fy + 60, finished(0.99f), null, params, SPACE)!!.letter != ' ')
    }

    @Test fun keysNotAboveTheSpaceBarAreNeverSpace() {
        val (zx, zy) = centre('z') // z is left of the space bar
        assertEquals('z', TapDecision.contextRule(KEYS, zx, zy + 60, finished(0.99f), null, params, SPACE)!!.letter)
    }

    @Test fun finishedWordGivesLettersLittlePull() {
        // After a complete word, a likely-ish continuation (s) shouldn't steal an edge tap on a
        val (ax, ay) = centre('a')
        val r = TapDecision.contextRule(KEYS, ax + 45, ay, finished(0.95f, 's' to 0.6f), null, params)!!
        assertEquals('a', r.letter)
    }

    @Test fun missedSpaceIsRecordedAsAFix() {
        val l = TapLabeler()
        val (vx, vy) = centre('v')
        val kb = KB.copy(space = listOf(250, 450, 500, 150))
        l.onLetterDeleted('v', vx.toInt(), (vy + 60).toInt(), 5, "later")
        val fix = l.onSpaceTyped(5, 1L, emptyList(), kb)!!
        assertEquals(" ", fix.word); assertEquals("later", fix.prefix)
        // A deleted letter from the top row isn't a missed space
        val (ex, ey) = centre('e')
        l.onLetterDeleted('e', ex.toInt(), ey.toInt(), 5, "later")
        assertNull(l.onSpaceTyped(5, 1L, emptyList(), kb))
    }
}

class LetterMixEndTest {
    @Test fun lettersAreScaledByWordFinished() {
        val lm = FloatArray(27) { if (it < 26) 0.9f / 26 else 0.1f }
        lm[26] = 0.9f
        val p = LetterMix.combine(lm, null, emptyList(), "later")!!
        assertEquals(27, p.size)
        assertEquals(0.9f, p[26], 1e-5f)
        assertEquals(0.1f, (0 until 26).sumOf { p[it].toDouble() }.toFloat(), 1e-4f)
    }
}

class TouchModelTest {
    @Test fun learnsConsistentOffsetAfterEnoughTaps() {
        val tm = TouchModel()
        repeat(TouchModel.MIN_TAPS - 1) { tm.learn('n', 0.05f, 0.3f) }
        assertEquals(0f, tm.forKey('n')[1], 1e-6f) // not used yet
        repeat(200) { tm.learn('n', 0.05f, 0.3f) }
        assertEquals(0.3f, tm.forKey('n')[1], 0.02f)
    }

    @Test fun ignoresOutliers() {
        val tm = TouchModel()
        repeat(100) { tm.learn('a', 0f, 0f) }
        repeat(10) { tm.learn('a', 2f, 2f) }
        assertEquals(0f, tm.forKey('a')[0], 1e-6f)
    }

    @Test fun accurateTyperStillGetsTheSamePullFromPredictions() {
        // Taps always very close to each key's centre: the spread never narrows below the
        // default, so a likely neighbour pulls an edge tap just as for a new user
        val tm = TouchModel()
        for (c in "abcdefghijklmnopqrstuvwxyz") repeat(300) { i -> tm.learn(c, if (i % 2 == 0) 0.03f else -0.03f, 0f) }
        assertEquals(TouchModel.DEFAULT_SD_X, tm.forKey('e')[2], 1e-4f)
        val (cx, cy) = centre('e')
        val r = TapDecision.contextRule(KEYS, cx + 40, cy, probs('r' to 0.7f), tm, TapDecision.Params(strength = 0.5f))!!
        assertEquals('r', r.letter)
    }

    @Test fun learnedOffsetMovesTheKey() {
        val tm = TouchModel()
        repeat(300) { tm.learn('v', 0f, 0.35f) } // always hits v low
        val (cx, cy) = centre('v')
        // A tap low on v, just inside the space below, still counts as v with the touch model
        val r = TapDecision.contextRule(KEYS, cx, cy + 60, null, tm, TapDecision.Params())!!
        assertEquals('v', r.letter)
    }
}

class LetterMixTest {
    @Test fun dictionaryDownweightsInvalidLetters() {
        val lm = FloatArray(26) { 1f / 26 }
        val p = LetterMix.combine(lm, setOf('r'), emptyList(), "sto")!!
        assertTrue(p['r' - 'a'] > 3 * p['x' - 'a'])
        assertEquals(1f, p.sum(), 1e-4f)
    }

    @Test fun personalWordsGetASay() {
        val lm = FloatArray(26) { 1f / 26 }
        val p = LetterMix.combine(lm, null, listOf("zarnaab" to 10), "zar")!!
        assertTrue(p['n' - 'a'] > 0.2f)
    }

    @Test fun flattenMakesFirstLetterGuessesWeaker() {
        val p = FloatArray(26) { 0.02f }; p['s' - 'a'] = 0.5f
        val f = LetterMix.flatten(p, LetterMix.WORD_START_EXPONENT)!!
        assertTrue(f['s' - 'a'] < 0.2f)
        assertTrue(f['s' - 'a'] > f['a' - 'a'])
        assertEquals(1f, f.sum(), 1e-4f)
    }

    @Test fun nothingKnownGivesNull() = assertNull(LetterMix.combine(null, null, emptyList(), ""))

    @Test fun dictionaryOnlyIsUniformOverValid() {
        val p = LetterMix.combine(null, setOf('a', 'e'), emptyList(), "th")!!
        assertEquals(0.5f, p['a' - 'a'], 1e-5f)
        assertEquals(0f, p['z' - 'a'], 1e-6f)
    }
}

private fun commit(typed: String, committed: String, manual: Boolean = false): TapCommit {
    val xs = typed.map { centre(it).first.toInt() }.toIntArray()
    val ys = typed.map { centre(it).second.toInt() }.toIntArray()
    return TapCommit(1L, typed, committed, manual, xs, ys, listOf("say"), KB)
}

class TapLabelerTest {
    @Test fun wordIsRecordedWhenTheNextOneStarts() {
        val l = TapLabeler()
        assertTrue(l.onCommit(commit("hello", "hello")).isEmpty())
        val r = l.onCommit(commit("there", "there")).single()
        assertEquals("hello", r.word); assertEquals(TapSource.ACCEPTED, r.source)
    }

    @Test fun autocorrectedAndPicked() {
        val l = TapLabeler()
        l.onCommit(commit("tge", "the"))
        assertEquals(TapSource.AUTOCORRECTED, l.onCommit(commit("cat", "car", manual = true)).single().source)
        assertEquals(TapSource.PICKED, l.onFinishInput().single().source)
    }

    @Test fun undoingAutocorrectMeansTypedWasRight() {
        val l = TapLabeler()
        l.onCommit(commit("zarnaab", "zebra"))
        l.onEditCommitted() // the backspace...
        val r = l.onRevert().single() // ...was an autocorrect undo
        assertEquals("zarnaab", r.word); assertEquals(TapSource.REVERTED, r.source)
    }

    @Test fun editingACommittedWordDropsItAsAWord() {
        val l = TapLabeler()
        l.onCommit(commit("hello", "hello"))
        l.onEditCommitted()
        // Not recorded as a tapped word; "there" isn't a correction of "hello", so no late fix either
        val out = l.onCommit(commit("there", "there"))
        assertTrue(out.isEmpty())
    }

    @Test fun midWordFixRecordsTheWrongTap() {
        val l = TapLabeler()
        val (ex, ey) = centre('e'); val (rx, ry) = centre('r')
        l.onLetterDeleted('e', (ex + 45).toInt(), ey.toInt(), 2)
        val fix = l.onLetterTyped('r', rx.toInt(), ry.toInt(), 2, 5L, emptyList(), KB)!!
        assertEquals("e", fix.typed); assertEquals("r", fix.word); assertEquals(TapSource.FIX, fix.source)
    }

    @Test fun retypingTheSameLetterOrFarAwayIsNotAFix() {
        val l = TapLabeler()
        val (ex, ey) = centre('e')
        l.onLetterDeleted('e', ex.toInt(), ey.toInt(), 2)
        assertNull(l.onLetterTyped('e', ex.toInt(), ey.toInt(), 2, 5L, emptyList(), KB))
        val (mx, my) = centre('m')
        l.onLetterDeleted('e', ex.toInt(), ey.toInt(), 2)
        assertNull(l.onLetterTyped('m', mx.toInt(), my.toInt(), 2, 5L, emptyList(), KB))
    }
}

class TapKeyFeedbackTest {
    @Test fun backsOffWhenChangedTapsKeepGettingDeleted() {
        TapKeyFeedback.reset()
        assertEquals(1f, TapKeyFeedback.strengthMultiplier(), 1e-6f)
        val m = TapKeyFeedback::class.java.getDeclaredMethod("record", Boolean::class.java).apply { isAccessible = true }
        repeat(30) { m.invoke(TapKeyFeedback, true) }
        assertTrue(TapKeyFeedback.strengthMultiplier() < 0.5f)
        TapKeyFeedback.reset()
        repeat(30) { m.invoke(TapKeyFeedback, false) }
        assertEquals(1f, TapKeyFeedback.strengthMultiplier(), 1e-6f)
        assertTrue(abs(TapKeyFeedback.strengthMultiplier() - 1f) < 1e-6f)
    }
}

class MissedSpaceSplitTest {
    private val dict = setOf("hello", "there", "this", "is", "what", "are", "you", "doing", "about", "inbox",
        "to", "be", "a", "the", "can", "cab", "on", "won't", "go", "home")
    private val isWord: (String) -> Boolean = { it.lowercase() in dict }
    private val letters = setOf('c', 'v', 'b', 'n')
    private fun split(s: String) = MissedSpaceSplit.bestSplit(s, letters, isWord)

    @Test fun splitsAtTheLetterAboveSpace() = assertEquals("hello there", split("hellobthere"))
    @Test fun nIsAboveSpaceToo() = assertEquals("this is", split("thisnis"))
    @Test fun keepsCapitals() = assertEquals("What are", split("Whatvare"))
    @Test fun realWordsAreLeftAlone() = assertNull(split("inbox"))
    @Test fun bothHalvesMustBeWords() = assertNull(split("hellobthera"))
    @Test fun onlyLettersAboveTheSpaceBar() = assertNull(split("hellokthere"))
    @Test fun singleLetterHalvesOnlyAOrI() {
        assertEquals("a home", split("achome"))
        assertNull(split("tbhome"))
    }
    @Test fun prefersTheMostBalancedSplit() = assertEquals("won't go", split("won'tbgo"))
}

class FuzzySplitTest {
    @Test fun editDistanceCountsSlips() {
        assertEquals(1f, FuzzySplit.editDistance("helo", "hello"), 1e-6f)
        assertEquals(1f, FuzzySplit.editDistance("teh", "the"), 1e-6f) // swapped letters count once
        assertEquals(FuzzySplit.APOSTROPHE_COST, FuzzySplit.editDistance("im", "i'm"), 1e-6f)
    }

    /** A tiny fake dictionary engine: suggestions are the known words closest to what was typed */
    private val known = mapOf("what" to 250, "time" to 240, "is" to 250, "it" to 250, "manager" to 200, "man" to 230, "age" to 210)
    private fun engine(typed: String) = object : FuzzySplit.Engine {
        override fun suggest(start: Int, end: Int, previousWord: String?): List<String> {
            val t = typed.substring(start, end).lowercase()
            return known.keys.sortedBy { FuzzySplit.editDistance(t, it) }.take(4)
        }
        override fun isWord(word: String) = word.lowercase() in known
        override fun frequency(word: String) = known[word.lowercase()] ?: -1
    }

    @Test fun fixesBothWords() {
        val r = FuzzySplit.find("whatbtiem", setOf('b', 'v', 'n', 'c'), engine("whatbtiem"), null)!!
        assertEquals("what time", r.text)
    }

    @Test fun doesNotSplitAMisspelledLongWord() {
        // "mannager" -> one change from "manager"; "man age" needs more
        val r = FuzzySplit.find("mannager", setOf('b', 'v', 'n', 'c'), engine("mannager"), null)
        assertTrue(r == null || !r.autocorrect)
    }

    @Test fun realWordsAreLeftAlone() =
        assertNull(FuzzySplit.find("manager", setOf('n'), engine("manager"), null))
}
