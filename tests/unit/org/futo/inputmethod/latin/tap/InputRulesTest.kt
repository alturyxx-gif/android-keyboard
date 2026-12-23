package org.futo.inputmethod.latin.tap

import org.futo.inputmethod.latin.common.Constants
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class InputRulesTest {
    @Test fun layoutAndPanelKeysKeepTheUndo() {
        for (k in listOf(Constants.CODE_SHIFT, Constants.CODE_SWITCH_ALPHA_SYMBOL, Constants.CODE_EMOJI,
                Constants.CODE_TO_NUMBER_LAYOUT, Constants.CODE_TO_ALT_0_LAYOUT, Constants.CODE_TO_ALPHA_0_LAYOUT,
                Constants.CODE_ALPHA_FROM_EMOJI, Constants.CODE_SYMBOL_SHIFT)) assertTrue("$k", InputRules.keepsUndo(k))
        // Typing, deleting, enter end it
        for (k in listOf('a'.code, ' '.code, Constants.CODE_DELETE, Constants.CODE_ENTER)) assertFalse("$k", InputRules.keepsUndo(k))
    }

    @Test fun onlyActionsThatOpenAPanelKeepTheUndo() {
        val old = InputRules.actionOpensPanel
        try {
            InputRules.actionOpensPanel = { it == 3 } // e.g. emoji opens a panel; others edit text
            assertTrue(InputRules.keepsUndo(Constants.CODE_ACTION_0 + 3))
            assertFalse(InputRules.keepsUndo(Constants.CODE_ACTION_0 + 4))
        } finally { InputRules.actionOpensPanel = old }
    }

    @Test fun commandsAndTags() {
        for (c in "$!/.?;>@#:%&+=~^|") assertTrue("$c", InputRules.startsCommand(c.code))
        // After these, words are corrected as usual
        for (c in " (\"'*_-[{\n") assertFalse("'$c'", InputRules.startsCommand(c.code))
        assertFalse(InputRules.startsCommand(-1)) // start of the field
        assertFalse(InputRules.startsCommand('a'.code))
    }

    @Test fun numbersAreLeftOutOfTheSentence() {
        assertEquals(listOf("meet", "at", "pm"), InputRules.withoutNumbers(listOf("meet", "at", "5", "pm")))
        assertEquals(listOf("the", "floor"), InputRules.withoutNumbers(listOf("the", "2nd", "floor")))
        assertTrue(InputRules.hasDigit("1080p")); assertFalse(InputRules.hasDigit("hello"))
    }

    @Test fun slangProtection() {
        assertTrue(InputRules.protectSlang(typedCount = 22, correctionCount = 0))   // wtf
        assertTrue(InputRules.protectSlang(typedCount = 8, correctionCount = 3))    // tryna vs "try a"
        assertFalse(InputRules.protectSlang(typedCount = 57, correctionCount = 600)) // im vs I'm: keep correcting
        assertFalse(InputRules.protectSlang(typedCount = 1, correctionCount = 0))   // typed once: still a typo
    }

    @Test fun fieldRules() {
        assertTrue(InputRules.allowsSplits("message")); assertTrue(InputRules.allowsSplits(null))
        assertFalse(InputRules.allowsSplits("search")); assertFalse(InputRules.allowsSplits("url"))
        assertTrue(InputRules.allowsAutocorrect("search"))
        assertFalse(InputRules.allowsAutocorrect("url")); assertFalse(InputRules.allowsAutocorrect("email address"))
    }

    @Test fun typingADigitStopsPredictingAhead() {
        val t = TouchAheadTracker { 0L }
        t.onInput("meet at", "a")
        assertEquals(TouchAheadTracker.Down.None, t.onTouch('5'))
    }
}

class FirstLetterTest {
    @Test fun yourHabitsLeadTheFirstLetter() {
        // After "see" you usually type "you"
        val p = LetterMix.firstLetter(null, listOf("you" to 9, "ya" to 3, "the" to 1))!!
        assertEquals(27, p.size)
        assertEquals(0f, p[26], 0f) // no "word finished" for a first letter
        assertTrue(p['y' - 'a'] > p['t' - 'a'] && p['t' - 'a'] > p['q' - 'a'])
        assertTrue("made less sure", p['y' - 'a'] < 0.6f)
    }

    @Test fun tooFewTimesUsesTheModelOnly() {
        val lm = FloatArray(27) { if (it == 'h' - 'a') 0.5f else 0.02f }
        val p = LetterMix.firstLetter(lm, listOf("you" to 1))!!
        val top = (0 until 26).maxBy { p[it] }
        assertEquals('h' - 'a', top)
    }

    @Test fun nothingKnown() = org.junit.Assert.assertNull(LetterMix.firstLetter(null, emptyList()))
}

class RecentAutocorrectionsTest {
    @Test fun offersWhatYouTyped() {
        val r = RecentAutocorrections; r.clear()
        r.onAutocorrected("long", "omg", "so")
        r.onAutocorrected("I'm", "im", null)
        assertEquals("omg", r.originalFor("long", "so"))
        assertEquals("omg", r.originalFor("Long", null))
        org.junit.Assert.assertNull(r.originalFor("long", "the"))   // different place in the text
        assertEquals("im", r.originalFor("I'm", "and"))
        org.junit.Assert.assertNull(r.originalFor("hello", null))
    }

    @Test fun revertedOnesAreForgottenAndOnlyTheLast50Kept() {
        val r = RecentAutocorrections; r.clear()
        r.onAutocorrected("wad", "wyd", null); r.onReverted()
        org.junit.Assert.assertNull(r.originalFor("wad", null))
        (0 until 60).forEach { r.onAutocorrected("w$it", "t$it", null) }
        org.junit.Assert.assertNull(r.originalFor("w5", null))
        assertEquals("t59", r.originalFor("w59", null))
        r.onAutocorrected("same", "same", null) // not an autocorrection
        org.junit.Assert.assertNull(r.originalFor("same", null))
    }
}

class RomanUrduTest {
    private val R = org.futo.inputmethod.latin.xlm.grammar.RomanUrdu

    @Test fun spellingVariants() {
        assertTrue("nai" in R.variantsOf("nahi")); assertTrue("nhi" in R.variantsOf("NAHI"))
        assertTrue("achha" in R.variantsOf("acha"))
        // different words stay different; English words aren't pulled in
        assertFalse("ki" in R.variantsOf("ko")); assertEquals(setOf("me"), R.variantsOf("me"))
        assertFalse("or" in R.variantsOf("aur")); assertFalse("main" in R.variantsOf("mein"))
        assertEquals(setOf("hello"), R.variantsOf("hello"))
    }

    @Test fun yourSpellingIsOfferedAndVariantsAreKnown() {
        val v = org.futo.inputmethod.latin.xlm.personal.RomanUrduVocabulary()
        repeat(5) { v.learn("nahi") }; repeat(2) { v.learn("nai") }
        assertEquals("nahi", v.preferredSpelling("nhi"))
        assertEquals("nahi", v.preferredSpelling("nai"))
        org.junit.Assert.assertNull(v.preferredSpelling("nahi")) // already your spelling
        assertTrue(v.knows("nhi"))
    }

    @Test fun urduKeyBoostingUsesUrduWords() {
        val p = LetterMix.fromWords(listOf("nahi" to 6, "nazar" to 1), "na")!!
        assertEquals(27, p.size)
        assertTrue(p['h' - 'a'] > p['z' - 'a'] && p['z' - 'a'] > p['q' - 'a'])
        org.junit.Assert.assertNull(LetterMix.fromWords(listOf("na" to 3), "na"))
    }
}

class MissingSpaceSplitTest {
    private val known = mapOf("i" to 250, "will" to 220, "also" to 200, "imma" to 120, "will's" to 10)
    private fun engine(typed: String) = object : FuzzySplit.Engine {
        override fun suggest(start: Int, end: Int, previousWord: String?): List<String> {
            val t = typed.substring(start, end).lowercase()
            return known.keys.sortedBy { FuzzySplit.editDistance(t, it) }.take(3)
        }
        override fun isWord(word: String) = word.lowercase() in known
        override fun frequency(word: String) = known[word.lowercase()] ?: -1
    }

    @Test fun findsALeftOutSpace() {
        val r = FuzzySplit.find("alsoimma", setOf('b', 'v', 'n', 'c'), engine("alsoimma"), null)!!
        assertEquals("also imma", r.text)
    }

    @Test fun stretchedWordsAreNotSplit() {
        assertTrue(MissedSpaceSplit.isStretched("youuuuuu"))
        assertTrue(MissedSpaceSplit.isStretched("aaaand"))
        assertFalse(MissedSpaceSplit.isStretched("allow"))
        assertNull(FuzzySplit.find("ohhhhnwill", setOf('b', 'v', 'n', 'c'), engine("ohhhhnwill"), null))
    }

    @Test fun aLoneLetterOnlyStartsAPair() {
        val words = setOf("go", "a", "lot", "i", "will")
        val isWord = { w: String -> w.lowercase() in words }
        assertNull(MissedSpaceSplit.bestSplit("gona", setOf('b', 'v', 'n', 'c'), isWord))
        assertEquals("a lot", MissedSpaceSplit.bestSplit("ablot", setOf('b', 'v', 'n', 'c'), isWord))
        assertEquals("i will", MissedSpaceSplit.bestSplit("ibwill", setOf('b', 'v', 'n', 'c'), isWord))
    }
}

class WordMergeTest {
    private val freq = mapOf("eve" to 104, "evening" to 130, "split" to 150, "another" to 180, "a" to 250,
        "nother" to -1, "my" to 220, "self" to 120, "myself" to 170, "some" to 200, "thing" to 160, "something" to 200,
        "go" to 200, "lol" to 90, "in" to 210, "spli" to -1)
    private val isWord = { w: String -> (freq[w.lowercase()] ?: -1) >= 0 }
    private val frequency = { w: String -> freq[w.lowercase()] ?: -1 }
    private val letters = setOf('c', 'v', 'b', 'n')
    private fun find(before: String, typed: String) =
        WordMerge.find(before, typed, letters, isWord, frequency, isWord(typed))

    @Test fun spaceInsteadOfALetterAboveIt() {
        val c = find("good eve ", "ing")!!
        assertEquals("evening", c.merged); assertEquals("eve ", c.removeBefore); assertTrue(c.autocorrect)
        // the text may or may not already include the piece being typed
        assertEquals("evening", find("good eve ing", "ing")!!.merged)
    }

    @Test fun anExtraSpace() {
        val c = find("there is a ", "nother")!!
        assertEquals("another", c.merged); assertTrue(c.autocorrect)
        assertEquals("split", find("spli ", "t")!!.merged)
        assertFalse(find("spli ", "t")!!.autocorrect) // one letter: only offered
    }

    @Test fun twoRealWordsStayApart() {
        assertNull(find("my ", "self"))
        assertNull(find("some ", "thing"))
        assertNull(find("go ", "lol"))
        // A 2-letter piece is only offered ("to re" isn't "tore")
        assertFalse(WordMerge.find("to ", "re", letters, { it in setOf("to", "tore") }, { 100 }, false)!!.autocorrect)
    }

    @Test fun onlyAfterExactlyOneSpaceAndAWord() {
        assertNull(find("eve  ", "ing"))
        assertNull(find("eve.", "ing"))
        assertNull(find("#eve ", "ing"))
        assertNull(find("", "ing"))
    }

    @Test fun appliesOnlyToTheSameText() {
        val c = find("good eve ", "ing")!!
        assertTrue(WordMerge.applies(c, "evening", "ing", "good eve ing"))
        assertTrue(WordMerge.applies(c, "evening", "ing", "eve ing"))
        assertFalse(WordMerge.applies(c, "in", "ing", "good eve ing"))
        assertFalse(WordMerge.applies(c, "evening", "ing", "good steve ing"))
        assertFalse(WordMerge.applies(c, "evening", "ingg", "good eve ingg"))
    }
}

class ApostropheFixTest {
    private val words = mapOf("how'd" to 74, "how's" to 135, "hows" to 35, "I'm" to 250, "don't" to 240, "they'd" to 90,
        "we're" to 200, "were" to 230)
    private val isWord = { w: String -> w in words }
    private val freq = { w: String -> words[w] ?: -1 }

    @Test fun addsTheMissingApostrophe() {
        assertEquals("how'd", ApostropheFix.find("howd", isWord, freq))
        assertEquals("How'd", ApostropheFix.find("Howd", isWord, freq))
        assertEquals("don't", ApostropheFix.find("dont", isWord, freq))
        assertEquals("they'd", ApostropheFix.find("theyd", isWord, freq))
        assertEquals("I'm", ApostropheFix.find("im", isWord, freq))
    }

    @Test fun nothingWithoutAMatch() {
        assertNull(ApostropheFix.find("hoxd", isWord, freq))
        assertNull(ApostropheFix.find("h0wd", isWord, freq))
    }
}

class NumberRowSlipTest {
    private val words = mapOf("deep" to 135, "dive" to 111, "deprive" to 90, "hello" to 200, "time" to 220, "ti" to 10,
        "me" to 230, "i" to 255)
    private val isWord = { w: String -> w.lowercase() in words }
    private val freq = { w: String -> words[w.lowercase()] ?: -1 }
    private val qwerty = NumberRowSlip.below(
        "1234567890".mapIndexed { i, d -> d to (i * 10f + 5f) },
        "qwertyuiop".mapIndexed { i, c -> c to (i * 10f + 5f) })

    @Test fun digitsMapToTheLetterBelow() {
        assertEquals('i', qwerty['8']); assertEquals('q', qwerty['1']); assertEquals('p', qwerty['0'])
        // a shifted number row still picks the nearest letter
        val shifted = NumberRowSlip.below(listOf('8' to 77f), "qwertyuiop".mapIndexed { i, c -> c to (i * 10f + 5f) })
        assertEquals('i', shifted['8'])
    }

    @Test fun onlyDigitsBetweenLetters() {
        assertTrue(NumberRowSlip.applies("deepd8ve"))
        assertTrue(NumberRowSlip.applies("h3llo"))
        assertFalse(NumberRowSlip.applies("b4"))
        assertFalse(NumberRowSlip.applies("covid19"))
        assertFalse(NumberRowSlip.applies("2nd"))
        assertFalse(NumberRowSlip.applies("hello"))
    }

    @Test fun findsTheWordOrTwoWords() {
        assertEquals("hello", NumberRowSlip.correction("h3llo", qwerty, isWord, freq))
        assertEquals("deep dive", NumberRowSlip.correction("deepd8ve", qwerty, isWord, freq))
        assertEquals("time", NumberRowSlip.correction("t8me", qwerty, isWord, freq))
        assertNull(NumberRowSlip.correction("gr8t", qwerty, isWord, freq))
    }
}

class StricterJoinTest {
    private val f = mapOf("rest" to 150, "restive" to 70, "ive" to 60, "I've" to 200, "eve" to 104, "evening" to 130, "in" to 210)
    private val isWord = { w: String -> w in f || w.lowercase() in f }
    private val freq = { w: String -> f[w] ?: f[w.lowercase()] ?: -1 }

    @Test fun aSlipOfACommonerWordIsFixedNotJoined() {
        // "ivw" is a slip of "ive"/"I've": fixed as itself, never joined into "restivw"-like words
        assertEquals(200, WordMerge.slipOf("ivw", listOf("I've", "ice"), freq))
        assertNull(WordMerge.slipOf("ing", listOf("in", "king", "wing"), freq)) // only different lengths
        val c = WordMerge.find("good eve ", "ing", setOf('c', 'v', 'b', 'n'), isWord, freq, false, listOf("in", "king"))!!
        assertTrue(c.autocorrect)
    }
}

class StillTypingSplitTest {
    private val known = mapOf("auto" to 120, "or" to 230, "autocorrect" to 60, "deep" to 135, "dive" to 111, "deprive" to 90)
    private fun engine(typed: String, continues: Boolean) = object : FuzzySplit.Engine {
        override fun suggest(start: Int, end: Int, previousWord: String?): List<String> {
            val t = typed.substring(start, end).lowercase()
            return known.keys.sortedBy { FuzzySplit.completionDistance(t, it) }.take(3)
        }
        override fun isWord(word: String) = word.lowercase() in known
        override fun frequency(word: String) = known[word.lowercase()] ?: -1
        override fun couldContinue() = continues
    }

    @Test fun aHalfTypedWordIsNeverSplitByAutocorrect() {
        val r = FuzzySplit.find("autocorr", setOf('c', 'v', 'b', 'n'), engine("autocorr", true), null)
        assertTrue(r == null || !r.autocorrect)
    }

    @Test fun unfinishedLettersAreNotMistakes() {
        assertEquals(0f, FuzzySplit.completionDistance("autocorr", "autocorrect"))
        // only letters after the end are free; a changed letter still counts
        assertEquals(1f, FuzzySplit.completionDistance("autocorr", "autocarr"))
    }
}

class CaseRulesTest {
    private val known = { w: String -> w == "NASA" }
    private fun shown(word: String, typed: String, capsLocked: Boolean = false, shifted: Boolean = false, autoCap: Boolean = false) =
        CaseRules.apply(word, CaseRules.style(typed, capsLocked, shifted, autoCap), known)

    @Test fun capsLockMakesEverythingCapitals() {
        assertEquals("DON'T", shown("don't", "DOMT", capsLocked = true))
        assertEquals("I'VE", shown("I've", "IVE", capsLocked = true))
        assertEquals("PAKISTAN", shown("Pakistan", "", capsLocked = true)) // predictions too
    }

    @Test fun lowercaseTypingGivesLowercaseWithAutoCapitalsOff() {
        assertEquals("i've", shown("I've", "ive"))
        assertEquals("pakistan", shown("Pakistan", "pakist"))
        assertEquals("dont", shown("DONT", "dont"))
        assertEquals("i", shown("I", "")) // next-word predictions
    }

    @Test fun aShiftedFirstLetterCapitalizes() {
        assertEquals("I've", shown("I've", "Ive"))
        assertEquals("Dont", shown("DONT", "Dont")) // the apostrophe fix adds the apostrophe
        assertEquals("Pakistan", shown("pakistan", "", shifted = true))
    }

    @Test fun withAutoCapitalsOnTheDictionaryCaseStaysButSavedCapitalsDont() {
        assertEquals("I've", shown("I've", "ive", autoCap = true))
        assertEquals("Pakistan", shown("Pakistan", "pakist", autoCap = true))
        assertEquals("dont", shown("DONT", "dont", autoCap = true))
        assertEquals("NASA", shown("NASA", "nasa", autoCap = true))
    }

    @Test fun savingAndTraining() {
        assertEquals("dont", CaseRules.forSaving("DONT", known))
        assertEquals("NASA", CaseRules.forSaving("NASA", known))
        assertEquals("Pakistan", CaseRules.forSaving("Pakistan", known))
        assertEquals("I", CaseRules.forSaving("I", known))
        assertEquals("I said no to Ali", CaseRules.lineForTraining("I SAID NO to Ali"))
        assertFalse(CaseRules.isAllCaps("I")); assertTrue(CaseRules.isAllCaps("DON'T"))
    }

    @Test fun wordMemoryIgnoresCase() {
        val m = org.futo.inputmethod.latin.xlm.personal.RecentPhraseMemory()
        m.learn(null, "DONT"); m.learn(null, "dont"); m.learn(null, "Dont")
        assertEquals(3, m.count("dont")); assertEquals(3, m.count("DONT"))
        // nothing is remembered in capitals
        m.learn(null, "OK"); m.learn(null, "OK")
        assertEquals(listOf("ok"), m.completions("o", minCount = 2).map { it.first })
    }

    @Test fun stretchedWords() {
        for (w in listOf("whattt", "okkkk", "yooo", "nahhh", "girllllll", "exactlyyy", "hiii")) assertTrue(w, MissedSpaceSplit.isStretched(w))
        for (w in listOf("all", "too", "coffee", "bookkeeper", "hello")) assertFalse(w, MissedSpaceSplit.isStretched(w))
    }
}

class PerformanceFixesTest {
    @Test fun indexedCompletionsMatchTheFullScan() {
        val r = kotlin.random.Random(3)
        val m = org.futo.inputmethod.latin.xlm.personal.RecentPhraseMemory()
        val counts = HashMap<String, Int>()
        val syll = listOf("ka", "ro", "ti", "ne", "sa", "mo", "lu", "pe", "Da", "BRO")
        repeat(20000) {
            val w = (1..r.nextInt(1, 4)).joinToString("") { syll[r.nextInt(syll.size)] }
            m.learn(null, w)
            val key = if (CaseRules.isAllCaps(w)) w.lowercase() else w
            counts[key] = (counts[key] ?: 0) + 1
        }
        for (p in listOf("k", "ka", "ro", "d", "Da", "bro", "x", "kaka")) {
            val expected = counts.entries.filter { it.value >= 2 && it.key.length > p.length && it.key.startsWith(p, ignoreCase = true) }
                .map { it.key to it.value }.sortedByDescending { it.second }
            val got = m.completions(p, 1000)
            assertEquals(p, expected.toSet(), got.toSet())
            assertEquals(p, expected.map { it.second }, got.map { it.second })
        }
    }

    @Test fun readingWhileLearningIsSafe() {
        val m = org.futo.inputmethod.latin.xlm.personal.RecentPhraseMemory()
        val errors = java.util.concurrent.atomic.AtomicInteger()
        val stop = java.util.concurrent.atomic.AtomicBoolean(false)
        val readers = (1..3).map {
            Thread {
                while (!stop.get()) try { m.completions("wo"); m.nextWords("the"); m.count("word") } catch (e: Exception) { errors.incrementAndGet() }
            }.apply { start() }
        }
        repeat(50000) { i -> m.learn("the", "word$i") }
        stop.set(true); readers.forEach { it.join() }
        assertEquals(0, errors.get())
    }

    @Test fun theKeyboardsOwnSearchIsReusedAndSearchesAreCapped() {
        var wholeWordSearches = 0; var searches = 0
        val typed = "helobthrebokaybwhatbtiem"
        val e = object : FuzzySplit.Engine {
            override fun suggest(start: Int, end: Int, previousWord: String?): List<String> {
                searches++; if (start == 0 && end == typed.length) wholeWordSearches++
                return listOf("hello", "there", "okay", "what", "time")
            }
            override fun isWord(word: String) = word in setOf("hello", "there", "okay", "what", "time")
            override fun frequency(word: String) = 150
        }
        FuzzySplit.find(typed, setOf('b', 'v', 'n', 'c'), e, null, singleSuggestions = listOf("helot"))
        assertEquals(0, wholeWordSearches)
        assertTrue("searches=$searches", searches <= FuzzySplit.MAX_SEARCHES)
        assertEquals(searches, FuzzySplit.lastSearches)
    }
}

class SwipeAdjustTest {
    private val keys = "qwertyuiop".mapIndexed { i, c -> LetterKey(c, i * 100f, 0f, 100f, 150f) } +
        "asdfghjkl".mapIndexed { i, c -> LetterKey(c, 50f + i * 100f, 150f, 100f, 150f) }

    @Test fun sentenceStarts() {
        assertTrue(SwipeAdjust.isSentenceStart(""))
        assertTrue(SwipeAdjust.isSentenceStart("   "))
        assertTrue(SwipeAdjust.isSentenceStart("Hello there. "))
        assertTrue(SwipeAdjust.isSentenceStart("really?! "))
        assertTrue(SwipeAdjust.isSentenceStart("he said \"stop.\" "))
        assertTrue(SwipeAdjust.isSentenceStart("first line\n"))
        assertFalse(SwipeAdjust.isSentenceStart("so "))
        assertFalse(SwipeAdjust.isSentenceStart("one, "))
    }

    @Test fun theTypingModelCanTurnOfIntoIf() {
        // engine scores at a sentence start, "if" swiped a bit towards "o"; the typing model's
        // measured scores for "Of", "If", "Is" starting a sentence (If is ~3.8 above Of)
        val engine = floatArrayOf(5.2f, 3.6f, 1.6f)              // of, if, is
        val lm = floatArrayOf(-13.2f, -9.4f, -11.0f)
        val r = SwipeAdjust.rerank(engine, lm, SwipeAdjust.SENTENCE_START_WEIGHT)
        assertTrue(r[1] > r[0])
        // a swipe clearly on "o" (engine gap ~5.5) stays "of"
        val r2 = SwipeAdjust.rerank(floatArrayOf(8.7f, 3.2f), floatArrayOf(-13.2f, -9.4f), SwipeAdjust.SENTENCE_START_WEIGHT)
        assertTrue(r2[0] > r2[1])
        // mid-sentence the typing model counts less
        val r3 = SwipeAdjust.rerank(floatArrayOf(5.2f, 3.6f), floatArrayOf(-13.2f, -9.4f), SwipeAdjust.MID_SENTENCE_WEIGHT)
        assertTrue(r3[0] > r3[1])
        // unscored candidates fall back, nothing breaks on mismatched sizes
        assertEquals(2, SwipeAdjust.rerank(floatArrayOf(1f, 2f), floatArrayOf(Float.NEGATIVE_INFINITY, -1f)).size)
        assertEquals(1f, SwipeAdjust.rerank(floatArrayOf(1f, 2f), floatArrayOf(-1f))[0])
        assertEquals("I'm", SwipeAdjust.midForm("i'm")); assertEquals("so", SwipeAdjust.midForm("so"))
    }

    @Test fun swipePointsAreShiftedBackByYourDrift() {
        // you land 0.2 key widths right of "i" and "o"
        val drifts = SwipeAdjust.drifts(keys) { c -> if (c == 'i' || c == 'o') floatArrayOf(0.2f, 0f, 0.3f, 0.3f) else floatArrayOf(0f, 0f, 0.3f, 0.3f) }
        assertEquals(2, drifts.size)
        val i = keys.first { it.letter == 'i' }
        val (dx, dy) = SwipeAdjust.driftAt(i.cx + 20f, i.cy, keys, drifts)
        assertTrue("dx=$dx", dx > 5f && dx <= 20f)
        assertEquals(0f, dy, 0.01f)
        // far away (left side) almost nothing
        val a = keys.first { it.letter == 'a' }
        assertTrue(kotlin.math.abs(SwipeAdjust.driftAt(a.cx, a.cy, keys, drifts).first) < 1f)
        val (xs, _) = SwipeAdjust.correct(intArrayOf((i.cx + 20f).toInt()), intArrayOf(i.cy.toInt()), 1, keys, drifts)
        assertTrue(xs[0] < i.cx + 20f)
        // no drifts learned: unchanged
        assertEquals(0f, SwipeAdjust.driftAt(i.cx, i.cy, keys, emptyList()).first)
    }
}

class ChatWordsTest {
    private val words = setOf("no", "yo", "hey", "ok", "so", "come", "too", "see")
    private val isWord = { w: String -> w.lowercase() in words }

    @Test fun chatAbbreviationsAreKept() {
        for (w in listOf("lmk", "omw", "jk", "gn", "iykyk", "LMK", "ngl")) assertTrue(w, InputRules.isChatAbbreviation(w))
        assertFalse(InputRules.isChatAbbreviation("hello"))
    }

    @Test fun shortDoubledWordsAreKept() {
        for (w in listOf("noo", "yoo", "heyy", "okk", "soo")) assertTrue(w, InputRules.isEmphasisDouble(w, isWord))
        assertFalse(InputRules.isEmphasisDouble("too", isWord))     // a word itself
        assertFalse(InputRules.isEmphasisDouble("comee", isWord))   // longer: a slip, still corrected
        assertFalse(InputRules.isEmphasisDouble("abb", isWord))     // "ab" isn't a word
        assertFalse(InputRules.isEmphasisDouble("see", isWord))
    }

    @Test fun twoWordFixesNeverEndInALoneLetter() {
        assertTrue(InputRules.endsWithLoneLetter("go a"))
        assertTrue(InputRules.endsWithLoneLetter("i age a"))
        assertFalse(InputRules.endsWithLoneLetter("can I"))
        assertFalse(InputRules.endsWithLoneLetter("a lot"))
        assertFalse(InputRules.endsWithLoneLetter("hello"))
    }
}

class MixedCaseAndBoostTest {
    @Test fun mixedCaseWordsAreKept() {
        for (w in listOf("IEMs", "iPhone", "macOS", "McDonald", "YouTube", "eBay", "PCs")) assertTrue(w, InputRules.isMixedCase(w))
        for (w in listOf("IEMS", "hello", "Hello", "I", "OK", "crZy", "helLo", "thE")) assertFalse(w, InputRules.isMixedCase(w))
        for (w in listOf("rq", "fsr", "stfu", "wtv", "oml")) assertTrue(w, InputRules.isChatAbbreviation(w))
        assertTrue(InputRules.isChatAbbreviation("ykw"))
    }

    @Test fun yourWordsGetASmallBoost() {
        val r = SwipeAdjust.withPersonalBoost(floatArrayOf(5.0f, 4.9f), listOf(0, 2))
        assertTrue(r[1] > r[0])          // typed twice before: wins a near tie
        val r2 = SwipeAdjust.withPersonalBoost(floatArrayOf(6.0f, 4.9f), listOf(0, 2))
        assertTrue(r2[0] > r2[1])        // but not a clear gap
        assertEquals(1, SwipeAdjust.withPersonalBoost(floatArrayOf(1f), listOf(0, 1)).size)
    }
}

class LaughterTest {
    @Test fun laughterIsKept() {
        for (w in listOf("hahaha", "AHAHAHAHA", "hehehe", "lololol", "hahah", "jajaja", "hehe", "jkjk")) {
            assertTrue(w, MissedSpaceSplit.isLaughter(w)); assertTrue(w, MissedSpaceSplit.isStretched(w))
        }
        for (w in listOf("hah", "banana", "hello", "aaaaa", "that", "noon")) assertFalse(w, MissedSpaceSplit.isLaughter(w))
        assertTrue(MissedSpaceSplit.isStretched("youuuu"))
        assertTrue(InputRules.isChatAbbreviation("lwk"))
    }
}

class KeptWordsTest {
    @Test fun wordsYouKeepAreNotChanged() {
        assertTrue(InputRules.isChatAbbreviation("abt")); assertTrue(InputRules.isChatAbbreviation("MHM"))
        assertTrue(InputRules.keptByHabit(13, 2))
        assertFalse(InputRules.keptByHabit(4, 0))      // not often enough yet
        assertFalse(InputRules.keptByHabit(104, 900))  // "im" -> "i'm" keeps working
        assertFalse(InputRules.keptByHabit(5, 3))
    }

    @Test fun aRealWordIsNotSwappedForADifferentOne() {
        val words = setOf("goodnight", "liar", "chick", "teal", "wont")
        val d = { a: String, b: String -> InputRules.isDifferentRealWord(a, b) { it in words } }
        assertTrue(d("goodnight", "goodbye")); assertTrue(d("Liar", "list"))
        assertFalse(d("chick", "chicken")); assertFalse(d("teal", "real")); assertFalse(d("wont", "won't"))
        assertFalse(d("helpo", "world"))               // not a word: corrected as usual
    }

    @Test fun acceptedCorrectionsAreCountedAndUndone() {
        fun entry(typed: String?, word: String, importance: Int) = org.futo.inputmethod.latin.xlm.HistoryLogForTraining(
            key = "", priorContext = "", ngramContext = "", committedWord = word, misspelledWord = typed,
            importance = importance, locale = "en", timeStamp = 0)
        val m = org.futo.inputmethod.latin.xlm.personal.RecentPhraseMemory()
        val fix = entry("abt", "about", 0)
        m.learnFromHistory(listOf(fix, entry("abt", "about", 0), entry("abt", "about", 1), entry("abt", "abt", 0), entry(null, "x", 0)))
        assertEquals(2, m.correctedCount("ABT"))
        m.learnCorrection(fix, -1); assertEquals(1, m.correctedCount("abt"))
        m.clear(); assertEquals(0, m.correctedCount("abt"))
    }

    @Test fun inLoveAfterIm() {
        val isW = { w: String -> w in setOf("love", "know") }
        assertEquals("in love", MissedSpaceSplit.inReading("inlove", isW))
        assertNull(MissedSpaceSplit.inReading("inxyz", isW))
        assertTrue(MissedSpaceSplit.prefersIn("I'm")); assertFalse(MissedSpaceSplit.prefersIn(null)); assertFalse(MissedSpaceSplit.prefersIn("yes"))
    }
}
