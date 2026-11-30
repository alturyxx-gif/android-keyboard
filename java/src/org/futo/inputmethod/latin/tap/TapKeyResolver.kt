package org.futo.inputmethod.latin.tap

import android.content.Context
import org.futo.inputmethod.keyboard.Key
import org.futo.inputmethod.keyboard.Keyboard

/**
 * Applies the context-aware decision (Tap plan, Stage 4) on top of FUTO's key detection.
 * Called by KeyDetector for every hit test; must be fast and must never make things worse
 * when it has nothing to go on.
 */
object TapKeyResolver {
    private var cachedKeyboard: Keyboard? = null
    private var letterKeys: List<LetterKey> = emptyList()
    private var keyByLetter: Map<Char, Key> = emptyMap()
    private var spaceKey: Key? = null
    private var spaceBox: LetterKey? = null
    @Volatile private var appContext: Context? = null

    fun attach(context: Context) {
        appContext = context.applicationContext
        TapPredictor.refreshSettings(context)
    }

    fun lettersOf(keyboard: Keyboard): List<LetterKey> = synchronized(this) {
        if (keyboard !== cachedKeyboard) {
            val keys = keyboard.sortedKeys.filter { Character.isLetter(it.code) }
                .distinctBy { Character.toLowerCase(it.code) }
            letterKeys = keys.map {
                LetterKey(Character.toLowerCase(it.code).toChar(), it.x.toFloat(), it.y.toFloat(),
                    it.width.toFloat(), it.height.toFloat())
            }
            keyByLetter = keys.associateBy { Character.toLowerCase(it.code).toChar() }
            spaceKey = keyboard.sortedKeys.firstOrNull { it.code == ' '.code }
            spaceBox = spaceKey?.let { LetterKey(' ', it.x.toFloat(), it.y.toFloat(), it.width.toFloat(), it.height.toFloat()) }
            cachedKeyboard = keyboard
        }
        letterKeys
    }

    fun spaceOf(keyboard: Keyboard): LetterKey? { lettersOf(keyboard); return spaceBox }

    /**
     * [baseKey] is what FUTO's detection chose. Returns the key to use (usually the same).
     */
    @JvmStatic
    fun resolve(keyboard: Keyboard?, x: Int, y: Int, baseKey: Key?): Key? {
        val result = resolveInner(keyboard, x, y, baseKey)
        if (keyboard != null && baseKey != null && TapRecording.loggingDecisions) remember(keyboard, x, y, baseKey, result)
        return result
    }

    private var lastOurs: Char? = null
    private var lastProbs: FloatArray? = null

    private fun resolveInner(keyboard: Keyboard?, x: Int, y: Int, baseKey: Key?): Key? {
        lastOurs = null; lastProbs = null
        if (keyboard == null || baseKey == null || !TapPredictor.enabled) return baseKey
        if (!Character.isLetter(baseKey.code)) return baseKey
        val snap = TapPredictor.current() ?: return baseKey
        val context = appContext ?: return baseKey
        val keys = lettersOf(keyboard)
        if (keys.size < 10) return baseKey
        // Only for keyboards made of plain lower/upper-case letters keys (not symbols pages)
        val params = TapDecision.Params(strength = TapPredictor.strength * TapKeyFeedback.strengthMultiplier())
        // No missed-space correction in search, URL and email-address fields
        val space = if (InputRules.allowsSplits(TapRecording.currentField())) spaceBox else null
        val r = TapDecision.contextRule(keys, x.toFloat(), y.toFloat(), snap.probs, TapPredictor.touchModel(context), params, space)
            ?: return baseKey
        lastOurs = r.letter; lastProbs = snap.probs
        val chosen = (if (r.letter == ' ') spaceKey else keyByLetter[r.letter]) ?: return baseKey
        if (Character.toLowerCase(chosen.code) != Character.toLowerCase(baseKey.code)) {
            // Only count it as "changed" when it differs from the key under the finger
            if (r.changed) TapKeyFeedback.onTapChanged()
            return chosen
        }
        return baseKey
    }

    // ---- logging (item 6): the last decisions, picked up when the letter goes in ----
    private data class Decision(val x: Int, val y: Int, val code: String)
    private val recent = ArrayDeque<Decision>()

    private fun charOf(k: Key?): Char? = k?.code?.let { c ->
        when { c == ' '.code -> ' '; Character.isLetter(c) -> Character.toLowerCase(c).toChar(); else -> null }
    }

    private fun remember(keyboard: Keyboard, x: Int, y: Int, baseKey: Key, result: Key?) {
        val futo = charOf(baseKey) ?: return
        val chosen = charOf(result) ?: return
        val keys = lettersOf(keyboard)
        val inSpace = spaceBox?.contains(x.toFloat(), y.toFloat()) == true
        val under = if (inSpace) ' ' else TapDecision.underFinger(keys, x.toFloat(), y.toFloat())?.letter ?: return
        val how = TapDecisionCode.how(under, futo, chosen, lastOurs, lastProbs != null)
        val code = TapDecisionCode.encode(under, chosen, how, lastProbs)
        synchronized(recent) {
            recent.addLast(Decision(x, y, code))
            while (recent.size > 16) recent.removeFirst()
        }
    }

    /** The latest decision for a tap at about (x, y), or null. */
    fun takeDecision(x: Int, y: Int): String? = synchronized(recent) {
        val d = recent.lastOrNull { kotlin.math.abs(it.x - x) <= 24 && kotlin.math.abs(it.y - y) <= 24 } ?: return null
        // Remove this tap's decisions only: with two thumbs the other finger's may still be needed
        recent.removeAll { kotlin.math.abs(it.x - d.x) <= 24 && kotlin.math.abs(it.y - d.y) <= 24 }
        d.code
    }
}
