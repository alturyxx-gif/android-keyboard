package org.futo.inputmethod.latin.tap

import android.content.Context
import android.util.Log
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.floatPreferencesKey
import kotlinx.serialization.json.Json
import org.futo.inputmethod.latin.uix.SettingsKey
import org.futo.inputmethod.latin.uix.getSetting
import org.futo.inputmethod.latin.xlm.LanguageModel
import org.futo.inputmethod.latin.xlm.LanguageModelScope
import org.futo.inputmethod.latin.xlm.grammar.RomanUrdu
import org.futo.inputmethod.latin.xlm.personal.PersonalisationStore
import java.io.File

/** Context-aware key detection on/off (Tap plan, Stage 4). Needs "Smart key-hit detection" on. */
val TapContextAware = SettingsKey(booleanPreferencesKey("tap_context_aware"), true)
/** How strongly likely letters pull taps near key edges (0 = touch only, 1 = strong). */
val TapStrength = SettingsKey(floatPreferencesKey("tap_strength"), 0.5f)
/** Draw the invisible key areas on the keyboard (for testing). */
val TapDebugOverlay = SettingsKey(booleanPreferencesKey("tap_debug_overlay"), false)

/**
 * Next-letter likelihoods for the next tap (Tap plan, Stage 3), worked out in the background
 * right after each key press, plus your touch model (Stage 2).
 *
 * Key detection asks [current]; it only uses a result computed for the latest key press
 * (otherwise FUTO's behaviour applies to that tap), so typing never waits.
 */
object TapPredictor {
    private const val TAG = "TapPredictor"

    data class Snapshot(val generation: Int, val prefix: String, val probs: FloatArray?)

    @Volatile private var generation = 0
    @Volatile private var snapshot: Snapshot? = null
    @Volatile var enabled = false
        private set
    @Volatile var strength = 0.5f
        private set
    @Volatile var debugOverlay = false
        private set
    /** Bumped when something the debug overlay draws has changed */
    @Volatile var overlayVersion = 0
        private set

    /** Set by the IME: the typing model if it's loaded and for the current language */
    var modelProvider: (() -> LanguageModel?)? = null
    /** Set by the IME: next letters the dictionaries allow after a prefix (for replay testing) */
    var dictionaryProvider: ((String) -> Set<Int>?)? = null


    // ---- touch model ----
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; allowStructuredMapKeys = true }
    private var touch: TouchModel? = null
    private var learnedSinceSave = 0
    private fun touchFile(context: Context) = File(context.filesDir, "tap-touch-model.json")

    fun touchModel(context: Context): TouchModel = synchronized(this) {
        touch ?: (try {
            touchFile(context).takeIf { it.isFile }?.readText()?.let { json.decodeFromString(TouchModel.serializer(), it) }
        } catch (e: Exception) { null } ?: TouchModel()).also { touch = it }
    }

    fun resetTouchModel(context: Context) = synchronized(this) {
        touch = TouchModel()
        touchFile(context).delete()
        overlayVersion++
    }

    private fun saveTouch(context: Context) {
        val text = synchronized(this) {
            learnedSinceSave = 0
            json.encodeToString(TouchModel.serializer(), touch ?: return)
        }
        val app = context.applicationContext
        Thread { try { touchFile(app).writeText(text) } catch (_: Exception) { } }
            .apply { priority = Thread.MIN_PRIORITY }.start()
    }

    /** Learn where you tap from a word whose intended letters are known. */
    fun learnTouch(context: Context, intended: String, tapX: IntArray, tapY: IntArray, keys: KeyBoxes, typed: String) {
        val tm = touchModel(context)
        var n = 0
        synchronized(this) {
            for (i in intended.indices) {
                if (i >= tapX.size || i >= typed.length) break
                // Only positions where the letter that went in is the one meant (typos are
                // learned from mid-word fixes instead)
                if (!intended[i].equals(typed[i], ignoreCase = true)) continue
                val k = keys.index(intended[i])
                if (k < 0) continue
                val (cx, cy) = keys.centre(k)
                tm.learn(intended[i], (tapX[i] - cx) / keys.w[k], (tapY[i] - cy) / keys.h[k])
                n++
            }
            learnedSinceSave += n
        }
        if (learnedSinceSave >= 200) saveTouch(context)
        if (n > 0) overlayVersion++
    }

    fun learnFix(context: Context, intended: Char, x: Int, y: Int, keys: KeyBoxes) {
        val tm = touchModel(context)
        val k = keys.index(intended)
        if (k < 0) return
        val (cx, cy) = keys.centre(k)
        synchronized(this) { tm.learn(intended, (x - cx) / keys.w[k], (y - cy) / keys.h[k]); learnedSinceSave++ }
    }

    // ---- next-letter likelihoods ----

    fun refreshSettings(context: Context) {
        enabled = context.getSetting(TapContextAware)
        strength = context.getSetting(TapStrength)
        debugOverlay = context.getSetting(TapDebugOverlay)
        overlayVersion++
    }

    /**
     * The prediction for the tap being decided, or null (use FUTO's behaviour). A finger that's
     * already down keeps the prediction it touched down with: the newer one is for the letter
     * after it (it was started when that finger touched).
     */
    @JvmStatic
    fun current(): Snapshot? {
        val p = activePointer
        if (p >= 0) synchronized(pointerSnapshots) { if (pointerSnapshots.containsKey(p)) return pointerSnapshots[p] }
        return snapshot?.takeIf { it.generation == generation }
    }

    @Volatile private var activePointer = -1
    private val pointerSnapshots = HashMap<Int, Snapshot?>()

    /** Set by the touch code while it detects the key for one finger (-1 = none) */
    @JvmStatic
    fun setActivePointer(pointer: Int) { activePointer = pointer }

    @JvmStatic
    fun onTouchUp(pointer: Int) { synchronized(pointerSnapshots) { pointerSnapshots.remove(pointer) } }

    /**
     * Called after every key event. [prefix]: letters of the word being typed ("" at the start
     * of a word). [dictValid]: next letters the dictionary allows (null if unknown).
     */
    @JvmStatic
    fun onInput(context: Context, prefix: String, prevWords: String?, dictValid: Set<Int>?,
                afterBackspace: Boolean, isPrivate: Boolean, blockReason: String?) {
        // Numbers in the sentence ("meet at 5 pm") aren't used as context for predictions
        val words = InputRules.withoutNumbers(prevWords?.split(' ')?.filter { it.isNotBlank() && it != "<S>" } ?: emptyList()).takeLast(12)
        val sentence = words.joinToString(" ")
        val valid = dictValid?.mapNotNull { cp -> Character.toLowerCase(cp).toChar().takeIf { it in 'a'..'z' } }?.toSet()
        val usable = enabled && !isPrivate && !afterBackspace && blockReason == null
        // Was this letter's prediction already started when the finger touched the key?
        val lift = ahead.onInput(if (usable) sentence else null, if (usable) prefix else null)
        if (usable && lift == TouchAheadTracker.Lift.KEEP) return // another finger is already down further ahead
        if (usable && lift == TouchAheadTracker.Lift.ATTACH) {
            if (prefix.isNotEmpty()) attachDictionary(generation, valid)
            return
        }

        val gen = ++generation
        snapshot = null
        overlayVersion++
        if (!enabled) { lastInfo = "off"; return }
        if (isPrivate) { lastInfo = "no prediction: private field"; return }
        if (afterBackspace) { lastInfo = "no prediction: after backspace (FUTO's behaviour)"; return }
        lastBlockReason = blockReason ?: "none"
        if (blockReason != null) { lastInfo = "no prediction: $blockReason"; return }
        // A word's first letter is barely predictable (the best guess is typically only 10-15%),
        // so predictions only start from the second letter; the first uses your touch model only.
        // (This also covers empty messages, and apps that report odd text before the cursor.)
        // A word's first letter: only with a previous word (your habits after it + the model)
        if (prefix.isEmpty() && words.isEmpty()) { lastInfo = "no prediction: first letter, nothing before it (touch model only)"; return }
        request(gen, sentence, prefix, valid)
    }

    /**
     * A finger touched a key ([code]: what it will type). The prediction for the letter after it
     * starts now rather than when the finger lifts, so a second thumb landing quickly still gets
     * it. Called right after key detection decided the touched key.
     */
    @JvmStatic
    fun onTouchDown(pointer: Int, code: Int) {
        if (!enabled) return
        // This finger's key was just decided with the current prediction: it keeps that one
        synchronized(pointerSnapshots) { pointerSnapshots[pointer] = snapshot?.takeIf { it.generation == generation } }
        val ch = when {
            code == ' '.code -> ' '
            code > 0 && Character.isLetter(code) -> Character.toLowerCase(code).toChar()
            code > 0 && Character.isDigit(code) -> code.toChar()
            else -> null
        }
        when (val d = ahead.onTouch(ch)) {
            is TouchAheadTracker.Down.Predict -> {
                val gen = ++generation
                snapshot = null
                overlayVersion++
                request(gen, d.sentence, d.prefix, null)
            }
            is TouchAheadTracker.Down.WordStart -> {
                val gen = ++generation
                snapshot = null
                overlayVersion++
                // Space touched: predict the next word's first letter now
                if (d.sentence.isNotBlank()) request(gen, d.sentence, "", null)
            }
            TouchAheadTracker.Down.None -> {}
        }
    }

    private val ahead = TouchAheadTracker()

    private fun request(gen: Int, sentence: String, prefix: String, valid: Set<Char>?) {
        val urdu = RomanUrdu.isMostlyRomanUrdu("$sentence $prefix")
        // Only the newest request matters: if the predictor is busy, this replaces any request
        // still waiting, so fast typing never builds up a queue
        pendingRequest = Request(gen, sentence, prefix, valid, urdu)
        if (!running) {
            running = true
            predictorThread.execute { drain() }
        }
    }

    /** The finger lifted on the expected key: add the dictionary's valid next letters. */
    private fun attachDictionary(gen: Int, valid: Set<Char>?) {
        if (valid == null) return
        synchronized(publishLock) {
            validFor = gen to valid
            val c = lastComputed
            if (c != null && c.gen == gen && generation == gen) {
                snapshot = Snapshot(gen, c.prefix, LetterMix.combine(c.lm, valid, c.personal, c.prefix))
                overlayVersion++
            }
        }
    }

    private class Computed(val gen: Int, val prefix: String, val lm: FloatArray?, val personal: List<Pair<String, Int>>)
    private val publishLock = Any()
    @Volatile private var validFor: Pair<Int, Set<Char>>? = null
    @Volatile private var lastComputed: Computed? = null

    private data class Request(val gen: Int, val sentence: String, val prefix: String, val valid: Set<Char>?, val urdu: Boolean)
    @Volatile private var pendingRequest: Request? = null
    @Volatile private var running = false

    /**
     * The predictor's own copy of the typing model, on its own thread with 1 CPU thread, so it
     * never queues in front of the keyboard's suggestions (which the keyboard waits for when
     * you press space) and never competes for many cores.
     */
    private val predictorThread = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "TapPredictor").apply { priority = Thread.NORM_PRIORITY - 1; isDaemon = true }
    }
    @Volatile private var ownModel: LanguageModel? = null
    @Volatile private var ownModelLoading = false

    private fun drain() {
        try {
            while (true) {
                val req = pendingRequest ?: break
                pendingRequest = null
                if (req.gen != generation) continue // already outdated
                val t0 = System.nanoTime()
                val model = if (req.urdu) null else ownModelOrStartLoading()
                val lm = model?.nextLetterProbsLocked(req.sentence, req.prefix)
                val personal = personalCompletions(req.prefix, req.urdu)
                val nextWords = if (req.prefix.isEmpty()) personalNextWords(req.sentence, req.urdu) else emptyList()
                val ms = (System.nanoTime() - t0) / 1_000_000
                val source = when {
                    req.urdu -> "Roman Urdu: dictionary"
                    lm != null -> "model"
                    model != null -> "model gave nothing; dictionary only"
                    else -> "model not loaded; dictionary only"
                }
                val probs = synchronized(publishLock) {
                    // The dictionary's view may have arrived while we computed (finger lifted)
                    val valid = req.valid ?: validFor?.takeIf { it.first == req.gen }?.second
                    val p = when {
                        req.prefix.isEmpty() -> LetterMix.firstLetter(lm, nextWords)
                        // Roman Urdu: letters from your Urdu words, not the English dictionary
                        req.urdu -> LetterMix.fromWords(personal, req.prefix)
                        else -> LetterMix.combine(lm, valid, personal, req.prefix)
                    }
                    lastComputed = Computed(req.gen, req.prefix, lm, personal)
                    if (generation == req.gen) {
                        snapshot = Snapshot(req.gen, req.prefix, p)
                    }
                    p
                }
                lastInfo = "'${req.prefix}': " + describe(probs) + " · $source · ${ms} ms · strength " +
                    "%.2f".format(strength * TapKeyFeedback.strengthMultiplier())
                overlayVersion++
            }
        } catch (e: Throwable) {
            Log.w(TAG, "Next-letter prediction failed", e)
            lastInfo = "prediction failed: ${e.javaClass.simpleName}: ${e.message}"
            lastError = lastInfo
        } finally {
            running = false
            // A request may have arrived just as we finished
            if (pendingRequest != null && !running) { running = true; predictorThread.execute { drain() } }
        }
    }

    /**
     * Returns the predictor's model if it's ready for the same model file and language as the
     * keyboard's; otherwise starts loading it in the background and returns null (that tap uses
     * dictionary + personal words only).
     */
    private fun ownModelOrStartLoading(): LanguageModel? {
        val main = modelProvider?.invoke() ?: return null
        val own = ownModel
        if (own != null && isCopyOf(main)) return if (own.mNativeState != 0L) own else null
        startLoadingCopy(main, if (own == null) "first prediction" else "typing model reloaded")
        return null
    }

    /**
     * The keyboard's model object our copy was made from. The keyboard makes a new object
     * whenever the model changes (language, a training run, strength or threads setting), so
     * a different object means our copy is out of date.
     */
    @Volatile private var copiedFrom: java.lang.ref.WeakReference<LanguageModel>? = null
    private fun isCopyOf(main: LanguageModel) = copiedFrom?.get() === main

    /** Called once the keyboard's typing model has finished loading: load our copy next. */
    fun warmUp() {
        if (!enabled) return
        val main = modelProvider?.invoke() ?: return
        if (ownModel != null && isCopyOf(main)) return
        startLoadingCopy(main, if (ownModel == null) "after the typing model" else "typing model reloaded")
    }

    /**
     * Loads the predictor's copy on its own lowest-priority thread, only after the keyboard's
     * model is loaded (never two loads at once), and not when the phone is short of memory.
     */
    private fun startLoadingCopy(main: LanguageModel, reason: String) {
        if (main.mNativeState == 0L) return
        synchronized(this) {
            if (ownModelLoading) return
            // Checked again under the lock: a load may have just finished
            if (ownModel != null && isCopyOf(main)) return
            ownModelLoading = true
        }
        val ctx = main.applicationContext
        // A copy of an older typing model (before a training run or a settings change): replace it
        if (ownModel != null) releaseModel()
        Thread {
            try {
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_LOWEST)
                if (lowOnMemory(ctx)) {
                    lastError = "skipped loading the predictor's model copy: the phone is low on memory"
                    return@Thread
                }
                val m = LanguageModel(ctx, null, main.modelInfoLoader, main.locale, threadsOverride = 1, label = "key predictor")
                m.loadReason = reason
                if (m.loadOnCurrentThread()) {
                    synchronized(this) { copiedFrom = java.lang.ref.WeakReference(main); ownModel = m }
                }
                else lastError = "the typing model copy did not load"
            } catch (e: Throwable) {
                Log.w(TAG, "Could not load the predictor's typing model", e)
                lastError = "loading the typing model failed: ${e.javaClass.simpleName}: ${e.message}"
            } finally {
                ownModelLoading = false
            }
        }.apply { name = "TapPredictorLoad"; isDaemon = true }.start()
    }

    private fun lowOnMemory(ctx: android.content.Context): Boolean = try {
        val am = ctx.getSystemService(android.content.Context.ACTIVITY_SERVICE) as android.app.ActivityManager
        val mi = android.app.ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        mi.lowMemory || mi.availMem < 1_000_000_000L
    } catch (e: Exception) { false }

    /** Why key boosting was off on the last key press ("none" = it was on), for the settings snapshot */
    @Volatile var lastBlockReason: String = "none"
        private set

    /** What happened on the last key press (shown in the debug view and on the settings page) */
    @Volatile var lastInfo: String = "nothing typed yet"
        private set
    @Volatile var lastError: String? = null
        private set

    private fun describe(p: FloatArray?): String {
        if (p == null) return "no information"
        val top = (0 until minOf(26, p.size)).sortedByDescending { p[it] }.take(3)
            .joinToString(" ") { "${'a' + it} ${(p[it] * 100).toInt()}%" }
        val end = if (p.size > 26) " · finished ${(p[26] * 100).toInt()}%" else ""
        return top + end
    }

    /** For the Tap accuracy page */
    fun statusText(): String = when {
        !enabled -> "Off"
        ownModel?.mNativeState?.let { it != 0L } == true -> "Typing model loaded (letter and word-finished predictions on)"
        ownModelLoading -> "Loading the typing model..."
        modelProvider?.invoke() == null -> "Typing model not available (dictionary and your words only; no missed-space correction)"
        else -> "Typing model not loaded yet: type a word to load it"
    }

    /** Free the predictor's model copy (e.g. when the typing model is reloaded). */
    fun releaseModel() {
        val m = ownModel ?: return
        ownModel = null
        // Closed on the predictor's own thread, so never while a prediction is using it
        predictorThread.execute { kotlinx.coroutines.runBlocking { m.closeInternalLocked() } }
    }

    /** Synchronous version for replay testing (runs on the typing model's thread). */
    suspend fun computeForReplay(sentence: String, prefix: String, valid: Set<Char>?): FloatArray? {
        val urdu = RomanUrdu.isMostlyRomanUrdu("$sentence $prefix")
        val lm = if (urdu) null else modelProvider?.invoke()?.nextLetterProbs(sentence, prefix)
        if (prefix.isEmpty()) return if (sentence.isBlank()) null else LetterMix.firstLetter(lm, personalNextWords(sentence, urdu))
        return LetterMix.combine(lm, valid, personalCompletions(prefix, urdu), prefix)
    }

    /** Words you've typed after the sentence's last word, with counts */
    private fun personalNextWords(sentence: String, urdu: Boolean): List<Pair<String, Int>> = try {
        val prev = sentence.trim().split(' ').lastOrNull { it.isNotBlank() }
        if (prev == null) emptyList()
        else (if (urdu) PersonalisationStore.urduMemory else PersonalisationStore.memory).nextWords(prev, limit = 40, minCount = 1)
    } catch (e: Exception) { emptyList() }

    private fun personalCompletions(prefix: String, urdu: Boolean): List<Pair<String, Int>> = try {
        if (prefix.isEmpty()) emptyList()
        else if (urdu) PersonalisationStore.urduVocab.letterSource(prefix)
        else PersonalisationStore.memory.completions(prefix, 8, minCount = 2)
    } catch (e: Exception) { emptyList() }
}

/** Combining the sources of next-letter likelihood (pure, unit tested). */
object LetterMix {
    /** Weight of letters the dictionary says can't continue any word */
    const val INVALID_FACTOR = 0.25f
    /** Share of probability given to letters continuing words you often type */
    const val PERSONAL_SHARE = 0.25f

    /**
     * Returns 27 values: a..z, then the probability that the word is finished. Letters are
     * scaled by (1 - finished), so after a complete word ("later") no letter gets much pull.
     * [lm]: the typing model's 27 values (or 26 letters only), or null.
     */
    fun combine(lm: FloatArray?, dictValid: Set<Char>?, personal: List<Pair<String, Int>>, prefix: String): FloatArray? {
        val p = FloatArray(26)
        val end = if (lm != null && lm.size >= 27) lm[26].coerceIn(0f, 1f) else 0f
        when {
            lm != null && lm.size >= 26 -> for (i in 0 until 26) p[i] = lm[i]
            !dictValid.isNullOrEmpty() -> dictValid.forEach { c -> if (c in 'a'..'z') p[c - 'a'] = 1f }
            personal.isEmpty() -> return null
            else -> p.fill(1f)
        }
        if (lm != null && !dictValid.isNullOrEmpty()) {
            for (i in 0 until 26) if (('a' + i) !in dictValid) p[i] *= INVALID_FACTOR
        }
        normalize(p)
        if (personal.isNotEmpty()) {
            val bonus = FloatArray(26)
            val total = personal.sumOf { it.second }.toFloat()
            for ((w, c) in personal) {
                if (w.length <= prefix.length) continue
                val l = w[prefix.length].lowercaseChar()
                if (l in 'a'..'z') bonus[l - 'a'] += c / total
            }
            if (bonus.sum() > 0f) {
                normalize(bonus)
                for (i in 0 until 26) p[i] = (1 - PERSONAL_SHARE) * p[i] + PERSONAL_SHARE * bonus[i]
            }
        }
        val out = FloatArray(27)
        for (i in 0 until 26) out[i] = p[i] * (1f - end)
        out[26] = end
        return out
    }

    /**
     * Next-letter likelihoods from words only (Roman Urdu sentences, where the English typing
     * model and dictionary don't apply), made a little less sure. Null if no word continues.
     */
    fun fromWords(words: List<Pair<String, Int>>, prefix: String): FloatArray? {
        val counts = FloatArray(26)
        var total = 0f
        for ((w, c) in words) {
            if (w.length <= prefix.length) continue
            val ch = w[prefix.length].lowercaseChar()
            if (ch in 'a'..'z') { counts[ch - 'a'] += c.toFloat(); total += c }
        }
        if (total <= 0f) return null
        val p = FloatArray(26) { (counts[it] + 0.2f) / (total + 5.2f) }
        val f = flatten(p, 0.7f)!!
        return FloatArray(27) { if (it < 26) f[it] else 0f }
    }

    /** Exponent applied to first-letter predictions (0 = ignore them, 1 = use as is) */
    const val WORD_START_EXPONENT = 0.5f
    /** Share of your own habits (the words you type after the previous word) in first-letter predictions */
    const val FIRST_LETTER_PERSONAL_SHARE = 0.7f
    /** Times you must have typed something after a word before your habits are used */
    const val FIRST_LETTER_MIN_COUNT = 3

    /**
     * First letter of a word (Tap plan follow-up): your habits after the previous word mixed with
     * the typing model, both made less sure. Measured on your 29k recorded first letters: 1.21 ->
     * 1.10 wrong per 100 (model alone 1.14, habits alone 1.11). Returns 27 values (no "finished").
     */
    fun firstLetter(lm: FloatArray?, nextWords: List<Pair<String, Int>>): FloatArray? {
        val counts = FloatArray(26)
        var total = 0
        for ((w, c) in nextWords) {
            val ch = w.firstOrNull()?.lowercaseChar() ?: continue
            if (ch in 'a'..'z') { counts[ch - 'a'] += c.toFloat(); total += c }
        }
        val personal = if (total >= FIRST_LETTER_MIN_COUNT) FloatArray(26) { (counts[it] + 0.3f) / (total + 7.8f) } else null
        val model = lm?.let { FloatArray(26) { i -> it[i] } }?.also { normalize(it) }
        val pf = flatten(personal, WORD_START_EXPONENT)
        val mf = flatten(model, WORD_START_EXPONENT)
        val mixed = when {
            pf != null && mf != null -> FloatArray(26) { FIRST_LETTER_PERSONAL_SHARE * pf[it] + (1 - FIRST_LETTER_PERSONAL_SHARE) * mf[it] }
            pf != null -> pf
            mf != null -> mf
            else -> return null
        }
        return FloatArray(27) { if (it < 26) mixed[it] else 0f }
    }

    /** Makes a distribution less sure: p^e, renormalised. */
    fun flatten(p: FloatArray?, e: Float): FloatArray? {
        if (p == null) return null
        val out = FloatArray(p.size) { Math.pow(p[it].toDouble().coerceAtLeast(1e-6), e.toDouble()).toFloat() }
        normalize(out)
        return out
    }

    private fun normalize(p: FloatArray) {
        val s = p.sum()
        if (s > 0f) for (i in p.indices) p[i] /= s
    }
}
