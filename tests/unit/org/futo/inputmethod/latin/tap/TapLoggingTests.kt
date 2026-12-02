package org.futo.inputmethod.latin.tap

import android.text.InputType
import android.view.inputmethod.EditorInfo
import kotlinx.serialization.json.Json
import org.futo.inputmethod.latin.swipe.SwipeCapture
import org.futo.inputmethod.latin.swipe.SwipeKeys
import org.futo.inputmethod.latin.swipe.SwipeLabeler
import org.futo.inputmethod.latin.swipe.SwipePath
import org.futo.inputmethod.latin.xlm.HistoryLogForTraining
import org.futo.inputmethod.latin.xlm.personal.TrainingDataBuilder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

private val KB10 = KeyBoxes(1000, 450, "qwertyuiopasdfghjklzxcvbnm",
    (0 until 26).map { (it % 10) * 100 }, (0 until 26).map { (it / 10) * 150 }, List(26) { 100 }, List(26) { 150 })

class FieldTypeTest {
    private fun t(variation: Int, ime: Int = 0, cls: Int = InputType.TYPE_CLASS_TEXT) = FieldType.classify(cls or variation, ime)

    @Test fun classifiesFields() {
        assertEquals("email address", t(InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS))
        assertEquals("url", t(InputType.TYPE_TEXT_VARIATION_URI))
        assertEquals("message", t(InputType.TYPE_TEXT_VARIATION_SHORT_MESSAGE))
        assertEquals("search", t(InputType.TYPE_TEXT_VARIATION_FILTER))
        assertEquals("search", t(0, EditorInfo.IME_ACTION_SEARCH))
        assertEquals("message", t(0, EditorInfo.IME_ACTION_SEND))
        assertEquals("text (multi-line)", t(InputType.TYPE_TEXT_FLAG_MULTI_LINE))
        assertEquals("text", t(0))
        assertEquals("number", t(0, 0, InputType.TYPE_CLASS_NUMBER))
    }
}

class TapDecisionCodeTest {
    @Test fun howItWasDecided() {
        assertEquals('n', TapDecisionCode.how('e', 'e', 'e', 'e', true))
        assertEquals('c', TapDecisionCode.how('e', 'e', 'r', 'r', true))   // our context rule moved it
        assertEquals('t', TapDecisionCode.how('e', 'e', 'r', 'r', false))  // touch model only
        assertEquals('f', TapDecisionCode.how('e', 'r', 'r', null, false)) // FUTO's boost alone
        assertEquals('b', TapDecisionCode.how('e', 'r', 'r', 'r', true))   // both agreed
        assertEquals('o', TapDecisionCode.how('e', 'r', 'e', 'e', true))   // ours put it back
    }

    @Test fun roundTrip() {
        val p = FloatArray(27); p['t' - 'a'] = 0.54f; p['d' - 'a'] = 0.18f; p['r' - 'a'] = 0.05f; p[26] = 0.39f
        val s = TapDecisionCode.encode('r', 't', 'c', p)
        assertEquals("rtc|t54d18r5|39", s)
        val d = TapDecisionCode.decode(s)
        assertEquals('r', d.under); assertEquals('t', d.chosen); assertEquals('c', d.how)
        assertEquals(listOf('t' to 54, 'd' to 18, 'r' to 5), d.top); assertEquals(39, d.finished)
        assertEquals("aan||", TapDecisionCode.encode('a', 'a', 'n', null))
        assertNull(TapDecisionCode.decode("aan||").finished)
    }
}

class TouchTimingsTest {
    @Test fun oneFinger() {
        val t = TouchTimings()
        t.onDown(0, 1000, 100, 100, 30f); t.onUp(0, 1080)
        t.onDown(0, 1250, 300, 100, 32f); t.onUp(0, 1330)
        assertEquals(TouchTimings.Info(-1, 80, 30f), t.take(100, 100))
        assertEquals(TouchTimings.Info(250, 80, 32f), t.take(300, 100))
    }

    /** Two thumbs: the next finger often lands before the previous one lifts. */
    @Test fun twoThumbsAreMatchedByPosition() {
        val r = Random(3)
        val t = TouchTimings()
        var time = 0L
        var right = 0; var total = 0
        var lastDown = -1L
        repeat(2000) { i ->
            val pointer = i % 2
            val x = r.nextInt(0, 1000); val y = r.nextInt(0, 450)
            time += r.nextLong(60, 220)
            val dur = r.nextLong(40, 140)
            t.onDown(pointer, time, x, y, 20f + pointer)
            // the letter goes in when the finger lifts, sometimes after the other finger is down
            t.onUp(pointer, time + dur)
            val info = t.take(x, y)
            total++
            if (info != null && info.duration.toLong() == dur && (lastDown < 0 || info.sincePrevious.toLong() == time - lastDown)) right++
            lastDown = time
        }
        assertTrue("$right of $total", right >= total * 0.99)
    }

    @Test fun unknownTapGivesNull() = assertNull(TouchTimings().take(10, 10))
}

class DeleteBurstTest {
    @Test fun modes() {
        val d = DeleteBurst()
        assertNull(d.end())
        repeat(3) { d.onBackspace(false, false, true) }
        assertEquals(DeleteBurst.Result("single", 3, false), d.end())
        d.onBackspace(false, false, true); repeat(9) { d.onBackspace(true, false, true) }
        assertEquals(DeleteBurst.Result("hold", 10, false), d.end())
        d.onBackspace(false, false, false); d.onBackspace(true, true, false)
        assertEquals(DeleteBurst.Result("words", 2, true), d.end())
        assertNull(d.end())
    }
}

class NextWordOutcomeTest {
    @Test fun outcomes() {
        val shown = listOf("the", "a", "my")
        assertEquals(NextWordOutcome.TAPPED to 2, NextWordOutcome.of(shown, "my", true))
        assertEquals(NextWordOutcome.TYPED_SHOWN to 0, NextWordOutcome.of(shown, "The", false))
        assertEquals(NextWordOutcome.TYPED_OTHER to -1, NextWordOutcome.of(shown, "your", false))
    }
}

class VoiceEditsTest {
    private var now = 0L
    private val v = VoiceEdits { now }

    @Test fun keptWhenNotEdited() {
        v.onListenStart(); now = 1500
        assertNull(v.onCommitted("hello there"))
        assertEquals(1500L, v.pending!!.listenMs)
        assertFalse(v.isQuiet())
        now += VoiceEdits.QUIET_MS + 1
        assertTrue(v.isQuiet())
        val d = v.finish()!!
        assertFalse(d.edited); assertEquals("hello there", d.transcript)
    }

    @Test fun editsAreCountedUntilYouMoveOn() {
        v.onCommitted("I'm going to the mall")
        now += 2000; repeat(4) { v.onBackspace() }; repeat(5) { v.onLetter() }
        now += 5000
        assertFalse(v.isQuiet())
        now += VoiceEdits.QUIET_MS + 1
        assertTrue(v.isQuiet())
        val d = v.finish()!!
        assertTrue(d.edited); assertEquals(4, d.backspaces); assertEquals(5, d.typed)
    }

    @Test fun nextClipFinishesThePrevious() {
        v.onCommitted("first"); v.onBackspace()
        val prev = v.onCommitted("second")!!
        assertEquals("first", prev.transcript); assertTrue(prev.edited)
    }

    @Test fun lettersBeforeAnyBackspaceAreNotEdits() {
        v.onCommitted("ok"); v.onLetter(); v.onLetter()
        assertEquals(0, v.pending!!.typed)
    }
}

class LateFixAndCorrectionsTest {
    private fun commit(typed: String, committed: String, time: Long, manual: Boolean = false, extras: TapRecord? = null) =
        TapCommit(time, typed, committed, manual, IntArray(typed.length) { 10 * it }, IntArray(typed.length) { 5 },
            listOf("see"), KB10, extras)

    @Test fun replacedWordIsLabelledWithWhatReplacedIt() {
        val l = TapLabeler()
        l.onCommit(commit("tryna", "try a", 1000))
        l.onEditCommitted()                                  // you went back into it
        val out = l.onCommit(commit("tryna", "tryna", 4000)) // and retyped it
        val r = out.single { it.kind == TapKind.REPLACE }
        assertEquals("try a", r.before); assertEquals("tryna", r.word); assertEquals("tryna", r.typed)
        assertEquals(TapSource.LATE_FIX, r.source); assertEquals("3", r.extra!!["seconds"])
    }

    @Test fun tooLateOrSameWordIsNotALateFix() {
        val l = TapLabeler()
        l.onCommit(commit("hello", "hello", 1000)); l.onEditCommitted()
        assertTrue(l.onCommit(commit("hello", "hello", 3000)).none { it.kind == TapKind.REPLACE })
        l.onCommit(commit("teh", "the", 10_000)); l.onEditCommitted()
        assertTrue(l.onCommit(commit("tea", "tea", 10_000 + TapLabeler.LATE_FIX_MS + 1)).none { it.kind == TapKind.REPLACE })
        l.onCommit(commit("teh", "the", 50_000)); l.onEditCommitted()
        assertTrue(l.onCommit(commit("tea", "tea", 52_000)).any { it.kind == TapKind.REPLACE }) // in time: counted
    }

    @Test fun lateFixMustBeACorrection() {
        val l = TapLabeler()
        assertTrue(l.isCorrectionOf("try a", "tryna"))
        assertTrue(l.isCorrectionOf("teh", "the"))
        assertTrue(l.isCorrectionOf("I dian", "Indian"))
        assertFalse(l.isCorrectionOf("hello", "there"))
        assertFalse(l.isCorrectionOf("a", "because"))
    }

    @Test fun revertKeepsWhatAutocorrectWanted() {
        val l = TapLabeler()
        l.onCommit(commit("wyd", "wad", 1000))
        val r = l.onRevert().single()
        assertEquals(TapSource.REVERTED, r.source); assertEquals("wyd", r.word); assertEquals("wad", r.before)
    }

    @Test fun extrasAreCarriedIntoTheRecord() {
        val l = TapLabeler()
        val ex = TapRecord(time = 0, kind = "", typed = "", word = "", source = "", tapX = emptyList(), tapY = emptyList(), keys = KB10,
            lang = "en", field = "message", tapT = listOf(-1, 120), tapDur = listOf(70, 80), tapSize = listOf(30f, 31f),
            dec = listOf("hhn||", "eec|e40a20o10|0"), offered = listOf("", "hi", "he"), slot = 1)
        l.onCommit(commit("hi", "hi", 1000, manual = true, extras = ex))
        val r = l.onCommit(commit("there", "there", 2000)).single()
        assertEquals("message", r.field); assertEquals(listOf(-1, 120), r.tapT); assertEquals(1, r.slot)
        assertEquals(TapSource.PICKED, r.source); assertEquals("eec|e40a20o10|0", r.dec!![1])
    }

    @Test fun switchesRemoveExtraText() {
        val word = TapRecord(time = 1, kind = TapKind.WORD, typed = "teh", word = "the", source = "autocorrected", tapX = listOf(1),
            tapY = listOf(1), keys = KB10, offered = listOf("the", "ten"), slot = -1, before = "x")
        val stripped = TapRecording.applySwitches(word, corrections = false)!!
        assertNull(stripped.offered); assertNull(stripped.slot); assertNull(stripped.before)
        assertEquals("the", stripped.word) // the kept word is part of the basic recording
        assertEquals(word, TapRecording.applySwitches(word, corrections = true))
        val replace = word.copy(kind = TapKind.REPLACE)
        assertNull(TapRecording.applySwitches(replace, false))
        assertNull(TapRecording.applySwitches(word.copy(kind = TapKind.GRAMMAR), false))
        val next = word.copy(kind = TapKind.NEXT, word = "my", offered = listOf("the", "my"), slot = 1, mode = NextWordOutcome.TAPPED)
        val n = TapRecording.applySwitches(next, false)!!
        assertEquals("", n.word); assertNull(n.offered); assertEquals(NextWordOutcome.TAPPED, n.mode); assertEquals(1, n.slot)
        val space = word.copy(kind = TapKind.SPACE, offered = null, slot = null, before = null, x = 5, y = 6)
        assertEquals(space, TapRecording.applySwitches(space, false))
    }
}

class RecordFormatTest {
    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true; explicitNulls = false }

    @Test fun oldRecordsStillLoad() {
        val v1 = """{"v":1,"time":5,"kind":"word","typed":"abc","word":"abc","source":"accepted","tapX":[1,2,3],"tapY":[4,5,6],""" +
                """"fixX":0,"fixY":0,"context":["x"],"keys":{"width":1,"height":1,"letters":"abc","x":[0],"y":[0],"w":[1],"h":[1]},"prefix":""}"""
        val r = json.decodeFromString(TapRecord.serializer(), v1)
        assertEquals("abc", r.word); assertNull(r.lang); assertNull(r.dec)
    }

    @Test fun newFieldsRoundTripAndEmptyOnesAreLeftOut() {
        val r = TapRecord(time = 5, kind = TapKind.SPACE, typed = "", word = "", source = "", tapX = emptyList(), tapY = emptyList(),
            keys = KB10, x = 400, y = 500, mode = " bc||", field = "message")
        val s = json.encodeToString(TapRecord.serializer(), r)
        assertFalse(s.contains("\"lang\"")); assertFalse(s.contains("\"offered\""))
        assertEquals(r, json.decodeFromString(TapRecord.serializer(), s))
    }

    @Test fun exportNewOnly() {
        val all = listOf("chunk_1_40.enc", "chunk_2_40.enc", "chunk_3_12.enc")
        assertEquals(listOf("chunk_3_12.enc"), TapRecording.chunksToExport(all, setOf("chunk_1_40.enc", "chunk_2_40.enc"), true))
        assertEquals(all, TapRecording.chunksToExport(all, setOf("chunk_1_40.enc"), false))
        assertEquals(1234L, TapRecording.chunkTime(java.io.File("chunk_1234_40.enc")))
    }
}

class SwipeOutcomeTest {
    private var now = 1000L
    private fun capture(cands: List<String>) = SwipeCapture(now,
        SwipePath(listOf(0.05f, 0.5f), listOf(0.2f, 0.2f), listOf(0f, 300f)),
        SwipeKeys("abcdefghijklmnopqrstuvwxyz", (0 until 26).map { it / 26f }, List(26) { 0.2f }), null, cands, emptyList())

    @Test fun everySwipeGetsAnOutcome() {
        val l = SwipeLabeler { now }
        l.onSwipe(capture(listOf("hello", "help")))
        l.onCommitted("hello")
        l.onSwipe(capture(listOf("hello", "help")))
        l.onCommitted("help")
        l.onSwipe(capture(listOf("bird", "bard")))
        l.onRejected(); now += 1000
        l.onCommitted("zebra")                      // not plausible for the path: deleted
        l.onSwipe(capture(listOf("tree", "three")))
        l.onCommitted("something")                  // not among the candidates: unclear
        val o = l.drainOutcomes().map { it.outcome }
        assertEquals(listOf("accepted", "picked", "deleted", "unclear"), o)
        assertTrue(l.drainOutcomes().isEmpty())
    }
}

class ModelCheckLinesTest {
    private fun e(word: String, prior: String, t: Long) = HistoryLogForTraining(
        key = prior + word, priorContext = prior, ngramContext = prior, misspelledWord = null, committedWord = word,
        importance = 1, locale = "en", timeStamp = t)

    @Test fun onlyMessagesSinceTheKeptRun() {
        val old = (0 until 30).map { e("w$it", "an old message number $it is", 100) }
        val fresh = (0 until 30).map { e("v$it", "a new message number $it is", 300) }
        val lines = TrainingDataBuilder.checkLines(old + fresh, sinceSeconds = 200)
        assertTrue(lines.isNotEmpty())
        assertTrue(lines.all { it.contains("new message") })
        assertTrue(lines.none { it.contains("old message") })
    }
}

class WordTapsTest {
    private fun tap(i: Int) = WordTaps.Tap(i, i, i.toFloat(), "d$i")

    @Test fun straightTyping() {
        val w = WordTaps()
        "hello".indices.forEach { w.onLetter(it, tap(it)) }
        assertEquals(listOf("d0", "d1", "d2", "d3", "d4"), w.take(5)!!.map { it.decision })
    }

    @Test fun backspaceAndRetypeReplacesTheLetter() {
        val w = WordTaps()
        w.onLetter(0, tap(0)); w.onLetter(1, tap(1)); w.onLetter(2, tap(2)) // "hek"
        w.onLetter(2, tap(9))                                                // backspace, then "l"
        w.onLetter(3, tap(3)); w.onLetter(4, tap(4))                          // "lo"
        assertEquals(listOf("d0", "d1", "d9", "d3", "d4"), w.take(5)!!.map { it.decision })
    }

    @Test fun deletedAtTheEndAndNotRetyped() {
        val w = WordTaps()
        (0 until 6).forEach { w.onLetter(it, tap(it)) } // "hellos", then backspace, then space
        assertEquals(5, w.take(5)!!.size)
    }

    @Test fun mismatchGivesNothing() {
        val w = WordTaps()
        w.onLetter(0, tap(0)); w.onLetter(1, tap(1))
        assertNull(w.take(4)) // e.g. a word picked up again after moving the cursor
        assertNull(w.take(2)) // and it's cleared after
    }

    @Test fun aNewWordStartsClean() {
        val w = WordTaps()
        w.onLetter(0, tap(0)); w.onLetter(1, tap(1))
        w.onLetter(0, tap(7))
        assertEquals(listOf("d7"), w.take(1)!!.map { it.decision })
    }
}

class SettingsSnapshotTest {
    private val base = mapOf("strength" to "1.50", "keyBoostingBlocked" to "none", "keyboardSize" to "1426x830",
        "touchModelTaps" to "1000", "predictorModel" to "loaded")

    @Test fun onlyRealChangesCount() {
        assertTrue(SettingsSnapshot.changed(null, base))
        assertFalse(SettingsSnapshot.changed(base, base + ("touchModelTaps" to "1050")))
        assertFalse(SettingsSnapshot.changed(base, base + ("predictorModel" to "loading")))
        assertFalse(SettingsSnapshot.changed(base, base + ("keyboardSize" to "?")))
        assertTrue(SettingsSnapshot.changed(base, base + ("keyBoostingBlocked" to "a screen reader (explore by touch) is on")))
        assertTrue(SettingsSnapshot.changed(base, base + ("strength" to "1.10")))
        // Blocked for one word or one app's field: not a settings change (482 snapshots in 2 days)
        assertFalse(SettingsSnapshot.changed(base, base + ("keyBoostingBlocked" to "a word with numbers (no key boosting)")))
        assertFalse(SettingsSnapshot.changed(base, base + ("keyBoostingBlocked" to "a command, tag or number (no key boosting)")))
        assertFalse(SettingsSnapshot.changed(base, base + ("keyBoostingBlocked" to "this app's text field asks for no autocorrect")))
        assertFalse(SettingsSnapshot.changed(base + ("keyBoostingBlocked" to "not in a word"), base))
    }
}

class TouchAheadTrackerTest {
    private var now = 0L
    private val t = TouchAheadTracker { now }
    private fun predict(d: TouchAheadTracker.Down) = (d as TouchAheadTracker.Down.Predict).prefix

    @Test fun predictionStartsAtTouch() {
        t.onInput("see you", "h")                 // "h" went in
        assertEquals("he", predict(t.onTouch('e'))) // touching e: predict the letter after "he" now
        assertEquals(TouchAheadTracker.Lift.ATTACH, t.onInput("see you", "he")) // e lifts: same word
    }

    @Test fun twoThumbsOverlapping() {
        t.onInput("see you", "h")
        assertEquals("he", predict(t.onTouch('e')))
        assertEquals("hel", predict(t.onTouch('l')))   // l touched before e lifted
        assertEquals(TouchAheadTracker.Lift.KEEP, t.onInput("see you", "he"))    // e lifts: "hel" is already running
        assertEquals(TouchAheadTracker.Lift.ATTACH, t.onInput("see you", "hel")) // l lifts
        assertEquals("hell", predict(t.onTouch('l')))
    }

    @Test fun keyChangedOnLiftMeansPredictAgain() {
        t.onInput("see you", "h")
        t.onTouch('w')
        assertEquals(TouchAheadTracker.Lift.NORMAL, t.onInput("see you", "he")) // it was e after all
        assertEquals("hel", predict(t.onTouch('l')))
    }

    @Test fun spaceStartsANewWordInTheSentence() {
        t.onInput("see", "you")
        assertEquals(TouchAheadTracker.Down.WordStart("see you"), t.onTouch(' ')) // predict the next word's first letter now
        assertEquals("t", predict(t.onTouch('t')).let { it })
        // the space lifts: new word, sentence now includes "you"
        assertEquals(TouchAheadTracker.Lift.KEEP, t.onInput("see you", ""))
        assertEquals(TouchAheadTracker.Lift.ATTACH, t.onInput("see you", "t"))
    }

    @Test fun autocorrectChangingTheWordMeansPredictAgain() {
        t.onInput("see", "yuo")
        t.onTouch(' ')
        t.onTouch('t')
        // autocorrect turned "yuo" into "you": the sentence differs from the guess
        assertEquals(TouchAheadTracker.Lift.NORMAL, t.onInput("see you", ""))
    }

    @Test fun heldOrCancelledTouchesAreForgotten() {
        t.onInput("see you", "h")
        t.onTouch('e')                    // held: becomes accents, no letter
        now += TouchAheadTracker.STALE_MS + 1
        assertEquals("ho", predict(t.onTouch('o'))) // builds on "h", not "he"
    }

    @Test fun nothingWhenPredictionsAreOff() {
        t.onInput(null, null)
        assertEquals(TouchAheadTracker.Down.None, t.onTouch('e'))
        t.onInput("a", "b")
        assertEquals(TouchAheadTracker.Down.None, t.onTouch(null)) // shift, symbols...
    }
}
