package org.futo.inputmethod.latin.tap

import android.text.InputType
import android.view.inputmethod.EditorInfo
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Pure pieces of the extra tap logging (no Android state), so they can be unit tested.
 * See TapRecording for where they're used.
 */

/** Item 13: the kind of text field, without the app's name. */
object FieldType {
    fun classify(inputType: Int, imeOptions: Int): String {
        val cls = inputType and InputType.TYPE_MASK_CLASS
        val variation = inputType and InputType.TYPE_MASK_VARIATION
        if (cls != InputType.TYPE_CLASS_TEXT) return when (cls) {
            InputType.TYPE_CLASS_NUMBER -> "number"
            InputType.TYPE_CLASS_PHONE -> "phone"
            InputType.TYPE_CLASS_DATETIME -> "date"
            else -> "other"
        }
        return when (variation) {
            InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS, InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS -> "email address"
            InputType.TYPE_TEXT_VARIATION_URI -> "url"
            InputType.TYPE_TEXT_VARIATION_EMAIL_SUBJECT -> "email subject"
            InputType.TYPE_TEXT_VARIATION_SHORT_MESSAGE, InputType.TYPE_TEXT_VARIATION_LONG_MESSAGE -> "message"
            InputType.TYPE_TEXT_VARIATION_PERSON_NAME -> "name"
            InputType.TYPE_TEXT_VARIATION_POSTAL_ADDRESS -> "address"
            InputType.TYPE_TEXT_VARIATION_FILTER -> "search"
            else -> when {
                (imeOptions and EditorInfo.IME_MASK_ACTION) == EditorInfo.IME_ACTION_SEARCH -> "search"
                (imeOptions and EditorInfo.IME_MASK_ACTION) == EditorInfo.IME_ACTION_SEND -> "message"
                (inputType and InputType.TYPE_TEXT_FLAG_MULTI_LINE) != 0 -> "text (multi-line)"
                else -> "text"
            }
        }
    }
}

/**
 * Item 6: what key detection decided for one tap, as a short string:
 *
 *     "<under><chosen><how>|<top 3 next letters with %>|<word finished %>"   e.g. "rtc|t54d18r5|39"
 *
 * how: n = nothing moved it, f = FUTO's dictionary boost, c = context predictions,
 * t = your touch model (no predictions for this tap), b = FUTO's boost and ours agreed,
 * o = ours put back the key under the finger after FUTO's boost moved it. ' ' = space.
 */
object TapDecisionCode {
    data class Decoded(val under: Char, val chosen: Char, val how: Char, val top: List<Pair<Char, Int>>, val finished: Int?)

    fun how(under: Char, futo: Char, chosen: Char, ours: Char?, hadProbs: Boolean): Char = when {
        chosen == under && futo == under -> 'n'
        chosen == under -> 'o'
        chosen == futo && ours == chosen -> 'b'
        chosen == futo -> 'f'
        hadProbs -> 'c'
        else -> 't'
    }

    fun encode(under: Char, chosen: Char, how: Char, probs: FloatArray?): String {
        val sb = StringBuilder().append(under).append(chosen).append(how).append('|')
        if (probs != null && probs.size >= 26) {
            (0 until 26).sortedByDescending { probs[it] }.take(3).forEach { i ->
                sb.append('a' + i).append((probs[i] * 100).roundToInt())
            }
            sb.append('|')
            if (probs.size > 26) sb.append((probs[26] * 100).roundToInt())
        } else sb.append('|')
        return sb.toString()
    }

    fun decode(s: String): Decoded {
        val parts = s.split('|')
        val head = parts[0]
        val top = Regex("([a-z])(\\d+)").findAll(parts.getOrElse(1) { "" }).map { it.groupValues[1][0] to it.groupValues[2].toInt() }.toList()
        return Decoded(head[0], head[1], head[2], top, parts.getOrNull(2)?.toIntOrNull())
    }
}

/**
 * Item 7: timing and touch size per tap. Fed by the touch code (down/up per finger) and read
 * when the letter goes in, matched by position (with two thumbs a letter can go in after the
 * other finger has already come down).
 */
class TouchTimings(private val keep: Int = 12) {
    data class Touch(val pointer: Int, val down: Long, var up: Long, val x: Int, val y: Int, val size: Float)
    data class Info(val sincePrevious: Int, val duration: Int, val size: Float)

    private val touches = ArrayDeque<Touch>()
    private var lastUsedDown = -1L

    fun onDown(pointer: Int, time: Long, x: Int, y: Int, size: Float) {
        touches.addLast(Touch(pointer, time, -1, x, y, size))
        while (touches.size > keep) touches.removeFirst()
    }

    fun onUp(pointer: Int, time: Long) {
        touches.lastOrNull { it.pointer == pointer && it.up < 0 }?.up = time
    }

    /** The touch that produced a letter at (x, y) (key-detection coordinates), or null. */
    fun take(x: Int, y: Int, maxDistance: Int = 60): Info? {
        val t = touches.filter { abs(it.x - x) <= maxDistance && abs(it.y - y) <= maxDistance }
            .minByOrNull { abs(it.x - x) + abs(it.y - y) } ?: return null
        val since = if (lastUsedDown < 0 || t.down < lastUsedDown) -1 else (t.down - lastUsedDown).toInt()
        lastUsedDown = t.down
        touches.remove(t)
        return Info(since, if (t.up >= 0) (t.up - t.down).toInt() else -1, t.size)
    }

    /** A new word: the gap to the previous word's last tap isn't "time between taps" */
    fun resetGap() { lastUsedDown = -1 }
}

/** Item 9: one burst of backspaces, reported when you do something else. */
class DeleteBurst {
    data class Result(val mode: String, val count: Int, val intoFinishedWord: Boolean)

    private var count = 0
    private var held = false
    private var words = false
    private var intoWord = false

    /** [repeat]: key held down; [wholeWords]: delete-whole-words mode; [composing]: inside the word being typed */
    fun onBackspace(repeat: Boolean, wholeWords: Boolean, composing: Boolean) {
        count++
        if (repeat) held = true
        if (wholeWords) words = true
        if (!composing) intoWord = true
    }

    fun onSwipeDelete() { count++; words = true; intoWord = true }

    /** Anything other than backspace: returns the finished burst, if any. */
    fun end(): Result? {
        if (count == 0) return null
        val r = Result(if (words) "words" else if (held) "hold" else "single", count, intoWord)
        count = 0; held = false; words = false; intoWord = false
        return r
    }
}

/** Item 3: what the prediction bar offered before a word, and what you did. */
object NextWordOutcome {
    const val TAPPED = "tapped"
    const val TYPED_SHOWN = "typed-shown"
    const val TYPED_OTHER = "typed-other"

    /** Returns (outcome, slot in [shown] or -1). */
    fun of(shown: List<String>, word: String, tapped: Boolean): Pair<String, Int> {
        val slot = shown.indexOfFirst { it.equals(word, ignoreCase = true) }
        return when {
            tapped -> TAPPED to slot
            slot >= 0 -> TYPED_SHOWN to slot
            else -> TYPED_OTHER to -1
        }
    }
}

/**
 * Item 10: a voice transcription and what you changed right after. Edits are counted until
 * you move on (next voice clip, leaving the field, or [QUIET_MS] after the last edit).
 */
class VoiceEdits(private val clock: () -> Long = System::currentTimeMillis) {
    companion object { const val QUIET_MS = 20_000L; const val WINDOW_MS = 120_000L }

    data class Pending(val time: Long, val transcript: String, val listenMs: Long, var backspaces: Int = 0,
                       var typed: Int = 0, var lastEdit: Long = 0)
    data class Done(val time: Long, val transcript: String, val listenMs: Long, val backspaces: Int, val typed: Int,
                    val edited: Boolean)

    private var listenStart = -1L
    var pending: Pending? = null
        private set

    fun onListenStart() { listenStart = clock() }

    /** A transcription went into the text. Returns the previous one if it's now finished. */
    fun onCommitted(transcript: String): Done? {
        val prev = finish()
        val now = clock()
        pending = Pending(now, transcript, if (listenStart >= 0) now - listenStart else -1, lastEdit = now)
        listenStart = -1
        return prev
    }

    fun onBackspace() { pending?.let { it.backspaces++; it.lastEdit = clock() } }
    fun onLetter() { pending?.let { if (it.backspaces > 0) { it.typed++; it.lastEdit = clock() } } }

    /** True when the current transcription's editing is over and it should be written now. */
    fun isQuiet(): Boolean {
        val p = pending ?: return false
        val now = clock()
        return now - p.time > WINDOW_MS || (p.backspaces > 0 && now - p.lastEdit > QUIET_MS) ||
                (p.backspaces == 0 && now - p.time > QUIET_MS)
    }

    fun finish(): Done? {
        val p = pending ?: return null
        pending = null
        return Done(p.time, p.transcript, p.listenMs, p.backspaces, p.typed, p.backspaces > 0)
    }
}

/** Item 14: settings that affect accuracy, written when they change. */
object SettingsSnapshot {
    /** Recorded, but changing on their own doesn't make a new snapshot (they change all the time) */
    val IGNORED = setOf("touchModelTaps", "predictorModel")

    /**
     * Key boosting blocked for one word or one text field (numbers, "$wa", an app's no-autocorrect
     * field) isn't a settings change: counted as "none". A screen reader or the setting itself is.
     */
    private fun normalized(key: String, value: String?): String? =
        if (key == "keyBoostingBlocked" && value != null &&
            (value.contains("(no key boosting)") || value == "not in a word" || value.contains("text field asks"))) "none"
        else value

    /** True when a setting that matters changed ("?" = not known yet, never a change) */
    fun changed(last: Map<String, String>?, now: Map<String, String>): Boolean {
        if (last == null) return true
        return now.any { (k, v) -> k !in IGNORED && v != "?" && normalized(k, last[k]) != normalized(k, v) }
    }
}

/**
 * Per-tap extras (timing, press length, size, key-detection decision) for the word being
 * typed, kept in step with its letters: a backspace and a retyped letter replace that letter's
 * entry; letters deleted at the end and not retyped are dropped when the word is finished.
 */
class WordTaps {
    data class Tap(val since: Int, val duration: Int, val size: Float, val decision: String)
    private val taps = ArrayList<Tap>()

    /** The letter at [index] went in */
    fun onLetter(index: Int, tap: Tap) {
        if (index == 0) taps.clear()
        while (taps.size > index) taps.removeAt(taps.size - 1)
        if (taps.size == index) taps.add(tap)
    }

    /** The finished word has [n] letters: its taps, or null if they don't line up */
    fun take(n: Int): List<Tap>? {
        while (taps.size > n) taps.removeAt(taps.size - 1)
        val out = if (taps.size == n && n > 0) taps.toList() else null
        taps.clear()
        return out
    }

    fun clear() = taps.clear()
}
