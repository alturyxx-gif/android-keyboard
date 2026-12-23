package org.futo.inputmethod.latin.xlm;

import android.content.Context
import android.util.Log
import android.widget.Toast
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.lifecycle.LifecycleCoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.futo.inputmethod.engine.general.OnGetSuggestedWordsCallbackWithInputStyle
import org.futo.inputmethod.keyboard.Keyboard
import org.futo.inputmethod.keyboard.KeyboardSwitcher
import org.futo.inputmethod.latin.BinaryDictionary
import org.futo.inputmethod.latin.BuildConfig
import org.futo.inputmethod.latin.Dictionary
import org.futo.inputmethod.latin.DictionaryFacilitator
import org.futo.inputmethod.latin.NgramContext
import org.futo.inputmethod.latin.Suggest
import org.futo.inputmethod.latin.SuggestedWords
import org.futo.inputmethod.latin.WordComposer
import org.futo.inputmethod.latin.SuggestedWords.SuggestedWordInfo
import org.futo.inputmethod.latin.SuggestionBlacklist
import org.futo.inputmethod.latin.common.ComposedData
import org.futo.inputmethod.latin.inputlogic.InputLogic
import org.futo.inputmethod.latin.settings.Settings
import org.futo.inputmethod.latin.uix.SettingsKey
import org.futo.inputmethod.latin.uix.USE_TRANSFORMER_FINETUNING
import org.futo.inputmethod.latin.uix.getSetting
import org.futo.inputmethod.latin.utils.SuggestionResults
import org.futo.inputmethod.latin.common.Constants
import org.futo.inputmethod.latin.xlm.grammar.RomanUrdu
import org.futo.inputmethod.latin.xlm.personal.Importance
import org.futo.inputmethod.latin.xlm.personal.PersonalisationStore
import kotlin.math.ceil


val AutocorrectThresholdSetting = SettingsKey(
    floatPreferencesKey("lm_autocorrect_threshold"),
    4.0f
)

val BinaryDictTransformerWeightSetting = SettingsKey(
    floatPreferencesKey("binary_dict_result_weight"),
    3.4f
)

val AllowTransformerOnNonQWERTYLayouts = SettingsKey(
    booleanPreferencesKey("allow_transformer_lm_on_non_qwerty"),
    false
)

internal fun SuggestedWordInfo.add(other: SuggestedWordInfo): SuggestedWordInfo {
    assert(mWord == other.mWord)

    val result = SuggestedWordInfo(
        mWord,
        mPrevWordsContext,
        (mScore.coerceAtLeast(0).toLong() + other.mScore.coerceAtLeast(0).toLong())
            .coerceAtMost(
                Int.MAX_VALUE.toLong()
            ).toInt(),
        SuggestedWordInfo.KIND_WHITELIST or SuggestedWordInfo.KIND_FLAG_APPROPRIATE_FOR_AUTO_CORRECTION,
        mSourceDict ?: other.mSourceDict,
        0,
        0
    )

    result.mOriginatesFromTransformerLM = mOriginatesFromTransformerLM || other.mOriginatesFromTransformerLM

    return result
}


internal fun SuggestedWordInfo.scoreAtLeast(other: SuggestedWordInfo): SuggestedWordInfo {
    val result = SuggestedWordInfo(
        mWord,
        mPrevWordsContext,
        mScore.coerceAtLeast(other.mScore + 1),
        SuggestedWordInfo.KIND_WHITELIST or SuggestedWordInfo.KIND_FLAG_APPROPRIATE_FOR_AUTO_CORRECTION,
        mSourceDict,
        0,
        0
    )

    return result
}

internal fun SuggestedWordInfo.scoreAtMost(other: SuggestedWordInfo): SuggestedWordInfo {
    val result = SuggestedWordInfo(
        mWord,
        mPrevWordsContext,
        mScore.coerceAtMost(other.mScore - 1),
        mKindAndFlags,
        mSourceDict,
        0,
        0
    )

    return result
}

private fun levenshteinDistance(s1: String, s2: String): Int {
    val len1 = s1.length
    val len2 = s2.length

    val dist = Array(len1 + 1) { IntArray(len2 + 1) }

    for (i in 0..len1) {
        dist[i][0] = i
    }
    for (j in 0..len2) {
        dist[0][j] = j
    }

    for (j in 1..len2) {
        for (i in 1..len1) {
            val cost = if (s1[i - 1] == s2[j - 1]) 0 else 1
            dist[i][j] = minOf(
                dist[i - 1][j] + 1,
                dist[i][j - 1] + 1,
                dist[i - 1][j - 1] + cost
            )
        }
    }

    return dist[len1][len2]
}

public class LanguageModelFacilitator(
    val context: Context,
    val inputLogic: InputLogic,
    val dictionaryFacilitator: DictionaryFacilitator,
    val settings: Settings,
    val keyboardSwitcher: KeyboardSwitcher,
    val lifecycleScope: LifecycleCoroutineScope,
    val suggestionBlacklist: SuggestionBlacklist,
    val suggestedWordsCallback: OnGetSuggestedWordsCallbackWithInputStyle
) {
    private val TAG = "LanguageModelFacilitator"
    private val userDictionary = UserDictionaryObserver(context)

    @Volatile private var languageModel: LanguageModel? = null
    /** Both words of an exact split must be at least this common (0..255) to autocorrect */
    private val MIN_SPLIT_WORD_FREQUENCY = 100
    /** Dictionary traversal session for the two-word correction (typing uses 0) */
    private val SPLIT_SESSION_ID = 2
    data class PredictionInputValues(
        val composedData: ComposedData,
        val ngramContext: NgramContext,
        val inputStyle: Int,
        val sequenceId: Int,
        /** Caps mode when this was asked for (WordComposer.CAPS_MODE_*): suggestions follow it */
        val capsMode: Int = WordComposer.CAPS_MODE_OFF
    )
    private val sharedFlow = MutableSharedFlow<PredictionInputValues>(replay = 0, extraBufferCapacity = 1)

    private var currentSequenceId = 0
    private val sequenceIdFinishedFlow = MutableSharedFlow<Pair<PredictionInputValues, SuggestedWords?>>(replay = 1, extraBufferCapacity = 1)

    @OptIn(ExperimentalCoroutinesApi::class)
    val languageModelScope = LanguageModelScope

    private var numConsecutiveTimeouts = 0
    private var transformerDisabled = false

    fun reportTimeout() {
        if(shouldPassThroughToLegacy()) return

        if(BuildConfig.DEBUG) Log.d(TAG, "Failed to complete prediction within the time!")
        numConsecutiveTimeouts += 1
        if(numConsecutiveTimeouts > 5) {
            transformerDisabled = true
            if(BuildConfig.DEBUG) Log.w(TAG, "Temporarily disabling transformer due to continuous timeouts")
        }
    }

    private var skipLanguage: String? = null
    private suspend fun runLanguageModel(values: PredictionInputValues): ArrayList<SuggestedWordInfo>? {
        if(transformerDisabled) return null

        val locale = dictionaryFacilitator.primaryLocale ?: return null
        if (!ensureModelObject(locale)) return null

        if(dictionaryFacilitator.mostConfidentLocale != languageModel?.locale) return null

        val keyboard = keyboardSwitcher.keyboard ?: return null

        val proximityInfoHandle = keyboard.proximityInfo.nativeProximityInfo

        val autocorrectThreshold = context.getSetting(AutocorrectThresholdSetting)

        try {
            return languageModel?.getSuggestions(
                values.composedData,
                values.ngramContext,
                proximityInfoHandle,
                autocorrectThreshold,
                userDictionary.getWords(listOf(locale)).map { it.word },
                arrayOf()
            )
        }catch (e: ModelLoadingException) {
            withContext(Dispatchers.Main) {
                Toast.makeText(
                    context,
                    "Unable to load Transformer model for ${locale.getDisplayLanguage(locale)}, it may be corrupted or unsupported.",
                    Toast.LENGTH_LONG
                ).show()
                transformerDisabled = true
                e.printStackTrace()
            }
            return null
        }
    }

    /** Creates the model object for [locale] if needed (not loaded yet); false if there's no model. */
    private suspend fun ensureModelObject(locale: java.util.Locale): Boolean {
        if ((languageModel == null && locale.language != skipLanguage) || (languageModel != null && languageModel?.locale?.language != locale.language)) {
            skipLanguage = null
            if(BuildConfig.DEBUG) Log.d(TAG, "Calling closeInternalLocked on model due to seeming locale change")
            languageModel?.closeInternalLocked()
            languageModel = null

            // TODO: Cache value so we're not hitting this repeatedly
            val options = ModelPaths.getModelOptions(context)
            val model = options[locale.language]
            if (model != null) {
                languageModel = LanguageModel(context, lifecycleScope, model, locale)
            } else {
                if(BuildConfig.DEBUG) Log.d(TAG, "no model for ${locale.language}")
                skipLanguage = locale.language
                return false
            }
        }
        return languageModel != null
    }

    /** True when the typing model for the current language is loaded and ready to use. */
    fun isModelReady(): Boolean {
        val m = languageModel ?: return false
        return m.mNativeState != 0L && m.locale.language == dictionaryFacilitator.primaryLocale?.language
    }

    private val preloading = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * Loads the typing model in the background before it's needed (keyboard opened, service
     * started), so the first key presses don't wait for it. Safe to call often.
     */
    fun preload(reason: String) {
        if (isModelReady() || shouldPassThroughToLegacySafe()) return
        if (!preloading.compareAndSet(false, true)) return
        lifecycleScope.launch(languageModelScope) {
            try {
                val locale = dictionaryFacilitator.primaryLocale ?: return@launch
                if (!ensureModelObject(locale)) return@launch
                val m = languageModel ?: return@launch
                if (m.mNativeState == 0L) m.loadReason = reason
                m.ensureLoaded()
                // The key predictor's own copy loads after this one, at low priority
                org.futo.inputmethod.latin.tap.TapPredictor.warmUp()
            } catch (e: ModelLoadingException) {
                transformerDisabled = true
                Log.e(TAG, "Preloading the typing model failed", e)
            } catch (e: Exception) {
                Log.w(TAG, "Preloading the typing model failed", e)
            } finally {
                preloading.set(false)
            }
        }
    }

    private fun shouldPassThroughToLegacySafe(): Boolean = try { shouldPassThroughToLegacy() } catch (e: Exception) { true }

    suspend fun getLanguageModelSuggestions(values: PredictionInputValues): ArrayList<SuggestedWordInfo>? {
        if(values.composedData.mTypedWord.length > BinaryDictionary.DICTIONARY_MAX_WORD_LENGTH-1)
            return null

        val lmSuggestions = runLanguageModel(values)
        return lmSuggestions
    }

    fun processAndMergeSuggestions(
        values: PredictionInputValues,
        suggestedWordsDict: SuggestedWords,
        lmSuggestions: ArrayList<SuggestedWordInfo>
    ): SuggestedWords? {
        var transformerWeight = context.getSetting(BinaryDictTransformerWeightSetting)
        if(dictionaryFacilitator.locales.size > 1) transformerWeight = 1.0f

        val suggestionResults = SuggestionResults(
            14, values.ngramContext.isBeginningOfSentenceContext, false)


        val reweightedSuggestions = lmSuggestions.mapIndexedNotNull { i, it ->
            if(transformerWeight == Float.NEGATIVE_INFINITY) { null } else {
                SuggestedWordInfo(
                    it.mWord,
                    it.mPrevWordsContext,
                    (it.mScore.toFloat() * transformerWeight).toLong().coerceAtMost(Int.MAX_VALUE.toLong() - lmSuggestions.size)
                        .toInt() - i + (lmSuggestions.size - 1),
                    it.mKindAndFlags,
                    it.mSourceDict,
                    it.mIndexOfTouchPointOfSecondWord,
                    it.mAutoCommitFirstWordConfidence
                ).apply {
                    this.mOriginatesFromTransformerLM = true
                }
            }
        }

        val maxWord = reweightedSuggestions.maxByOrNull { it.mScore }

        val suggestedWordsDictList = suggestedWordsDict.mSuggestedWordInfoList.filter {
            suggestionBlacklist.isSuggestedWordOk(it)
                // The dictionary's own two-word fixes ending in a lone letter ("gona" -> "go a")
                && !org.futo.inputmethod.latin.tap.InputRules.endsWithLoneLetter(it.mWord)
        }.toMutableList()

        var maxWordDict = suggestedWordsDictList.maxByOrNull {
            if(it == suggestedWordsDict.typedWordInfo
                || it.isKindOf(SuggestedWordInfo.KIND_EMOJI_SUGGESTION)) Int.MIN_VALUE else it.mScore
        }

        val maxNonWhitelistWordDict = suggestedWordsDictList.maxByOrNull {
            if(it == suggestedWordsDict.typedWordInfo
                || it.isKindOf(SuggestedWordInfo.KIND_EMOJI_SUGGESTION)
                || (it.isKindOf(SuggestedWordInfo.KIND_WHITELIST) && it.mSourceDict?.mDictType == "main")) Int.MIN_VALUE else it.mScore
        }

        // English language has some shortcuts, e.g. "bot" -> "not",    "hid" -> "his"
        // These are common misspellings and usually useful corrections, but if the language model
        // believes the original word fits better in the context we should skip the shortcut,
        // else it's impossible to type these words without manually skipping correction in
        // suggestion bar
        if(maxWordDict != null && maxNonWhitelistWordDict != null && maxNonWhitelistWordDict != maxWordDict && maxNonWhitelistWordDict.mWord == maxWord?.mWord) {
            val idx = suggestedWordsDictList.indexOf(maxWordDict)
            suggestedWordsDictList.remove(maxWordDict)
            suggestedWordsDictList.add(idx, maxWordDict.scoreAtMost(maxNonWhitelistWordDict))
            maxWordDict = maxNonWhitelistWordDict
        }

        val bothAlgorithmsCameToSameConclusion = maxWordDict?.mWord == maxWord?.mWord

        var autocorrectWord: SuggestedWordInfo? = null
        val filtered = mutableListOf<SuggestedWordInfo>()
        if(bothAlgorithmsCameToSameConclusion && maxWord != null && maxWordDict != null){
            if(BuildConfig.DEBUG) Log.d(TAG, "both algorithms came to same conclusion, autocorrect to ${maxWord.mWord}")
            // We can be pretty confident about autocorrecting this
            val clone = maxWord.add(maxWordDict)
            autocorrectWord = clone
            suggestionResults.add(clone)
            filtered.add(maxWordDict)
            filtered.add(maxWord)
        }
        // In some cases the LM will predict an uppercased word but dictionary predicts lowercased,
        // we should prefer the lowercase version to reduce automatically capitalizing which can be
        // annoying
        val bothAlgorithmsCameToSameConclusionButLowerCased = maxWordDict?.mWord == maxWord?.mWord?.lowercase()
        if(bothAlgorithmsCameToSameConclusionButLowerCased && maxWord != null && maxWordDict != null) {
            if(BuildConfig.DEBUG) Log.d(TAG, "both algorithms came to same conclusion but lowercased, autocorrect to ${maxWord.mWord}")
            val clone = maxWordDict.scoreAtLeast(maxWord)
            autocorrectWord = clone
            suggestionResults.add(clone)
            filtered.add(maxWordDict)
        }

        if(transformerWeight <= 0.0f) {
            if(suggestedWordsDictList.isEmpty()) {
                transformerWeight = 1.0f
            }
        }

        // Add reweightedSuggestions, with space replacement logic. It can replace one of the LM
        // suggestions if the top dictionary result has a space, based on heuristics about the
        // relative quality of the LM suggestion
        val spaceReplacementPossible = maxWordDict != null && maxWordDict.word.count { it == ' ' } == 1
        var spaceReplacementPerformed = false
        for(i in 0 until reweightedSuggestions.size) {
            val word = reweightedSuggestions[i]
            if(filtered.contains(word)) continue

            if(!spaceReplacementPerformed && spaceReplacementPossible && (
                        // If the dict score is high enough, allow the space suggestion
                        ((maxWordDict.mScore) > (word.mScore / 3))
                                // Most LM-generated dashed suggestions are distractions, so accept the space suggestion
                                || (word.word.contains('-'))
                                // If the typed word is much longer than the transformer word, just accept the space suggestion
                                || (values.composedData.mTypedWord.length > ceil(word.word.length * 3.0 / 2.0))
                        )
            ) {
                val clone = maxWordDict.scoreAtLeast(word)
                suggestionResults.add(clone)
                spaceReplacementPerformed = true
                continue
            }

            suggestionResults.add(word)
        }

        if(maxWordDict?.mSourceDict?.mDictType == Dictionary.TYPE_USER_HISTORY
            && maxWordDict.mScore > 100
            && maxWord != null
            && (maxWordDict.mWord == values.composedData.mTypedWord || maxWordDict.mWord.length > 1)
        ) {
            if(BuildConfig.DEBUG) Log.d(TAG, "type user history found")
            val clone = maxWordDict.scoreAtLeast(maxWord)
            suggestionResults.add(clone)
        }

        suggestionResults.mRawSuggestions?.addAll(reweightedSuggestions.filter { !filtered.contains(it) })
        if(transformerWeight != Float.POSITIVE_INFINITY) {
            suggestedWordsDictList?.let { words ->
                suggestionResults.addAll(words.filter {
                    it != suggestedWordsDict.typedWordInfo && !filtered.contains(
                        it
                    )
                })
            }
        }

        val settingsValues = settings.current ?: return null
        val locale = dictionaryFacilitator.primaryLocale ?: return null
        val wordComposer = inputLogic.mWordComposer ?: return null

        // ---- Custom build: Roman Urdu protection and instant learning ----
        val typedWord = values.composedData.mTypedWord
        val sentenceSoFar = values.ngramContext.fullContext.trim().lines().lastOrNull() ?: ""
        // A letter held for effect ("whattt", "hiii", "broooo"): kept as typed, the plain word
        // offered beside it (you undid 64% of autocorrections on these)
        val stretched = typedWord.isNotEmpty() && org.futo.inputmethod.latin.tap.MissedSpaceSplit.isStretched(typedWord)
        // Chat abbreviations (lmk, omw, jk...) and short doubled words ("noo", "heyy"): kept too
        val chatWord = typedWord.isNotEmpty() && (org.futo.inputmethod.latin.tap.InputRules.isChatAbbreviation(typedWord)
                || org.futo.inputmethod.latin.tap.InputRules.isMixedCase(typedWord)
                || org.futo.inputmethod.latin.tap.InputRules.isEmphasisDouble(typedWord) {
                    dictionaryFacilitator.isValidSpellingWord(it) || dictionaryFacilitator.isValidSpellingWord(it.lowercase())
                })
        val protectTyped = typedWord.isNotEmpty() && (stretched || chatWord || (trainingEnabled
                && (PersonalisationStore.urduVocab.shouldProtect(typedWord, sentenceSoFar) || isYourSlang(typedWord, suggestionResults)))
                // "goodnight" -> "goodbye": a real word changed into quite a different one
                || (suggestionResults.firstOrNull()?.mWord?.let { top ->
                    org.futo.inputmethod.latin.tap.InputRules.isDifferentRealWord(typedWord, top) { dictionaryFacilitator.isValidSpellingWord(it) }
                } ?: false))
        if(trainingEnabled) {
            addInstantSuggestions(suggestionResults, typedWord, sentenceSoFar, protectTyped)
        } else if(protectTyped) {
            val top = suggestionResults.maxOfOrNull { it.mScore } ?: 1000
            suggestionResults.add(SuggestedWordInfo(typedWord, "", top + 1, SuggestedWordInfo.KIND_TYPED, null, 0, 0))
        }
        val exactFixAdded = !protectTyped && (addApostropheFix(suggestionResults, typedWord, sentenceSoFar, suggestedWordsDictList)
                || addNumberRowFix(suggestionResults, typedWord))
        if(!protectTyped && !exactFixAdded) addMissedSpaceSplit(suggestionResults, typedWord, sentenceSoFar, values, suggestedWordsDictList)
        addWordMerge(suggestionResults, typedWord, values, protectTyped, suggestedWordsDictList)
        // Tapping a word you typed earlier that autocorrect changed: offer what you typed first
        // (a word picked up again is never autocorrected, so this only shows it)
        if(inputLogic.mWordComposer.isResumed && typedWord.isNotEmpty()) {
            val prev = sentenceSoFar.trim().split(' ').lastOrNull { it.isNotBlank() }
            org.futo.inputmethod.latin.tap.RecentAutocorrections.originalFor(typedWord, prev)?.let { original ->
                val top = suggestionResults.maxOfOrNull { it.mScore } ?: 0
                suggestionResults.add(SuggestedWordInfo(original, "", top + 1, SuggestedWordInfo.KIND_CORRECTION, null, 0, 0))
            }
        }

        // Suggestions in the case you're typing in (caps lock -> CAPITALS, lowercase -> lowercase)
        val cased = applyTypingCase(suggestionResults, typedWord, values.capsMode, settingsValues.mAutoCap)
        wordComposer.adviseCapitalizedModeBeforeFetchingSuggestions(values.capsMode)

        val suggestedWords = Suggest.obtainNonBatchedInputSuggestedWords(
            wordComposer,
            values.inputStyle,
            settingsValues.mAutoCorrectionEnabledPerUserSettings && !protectTyped
                    && org.futo.inputmethod.latin.tap.InputRules.allowsAutocorrect(org.futo.inputmethod.latin.tap.TapRecording.currentField())
                    && topIsKnownWord(suggestionResults, suggestedWordsDictList),
            -1,
            locale,
            cased,
            settingsValues.mAutoCorrectionThreshold,
            // A digit slipped in from the number row may be autocorrected (it's a typo, not a number)
            settingsValues.mIsNumberRowEnabled || numberRowFixFor == typedWord
        )


        if(BuildConfig.DEBUG) {
            val dmpw: (SuggestedWordInfo?) -> String = { v -> v?.let { "${it.mWord}:${it.mScore}:${it.mKindAndFlags}:${it.mSourceDict?.mDictType}" } ?: "[null]" }
            val dmp: (List<SuggestedWordInfo>?) -> String = { v -> v?.joinToString { dmpw(it) } ?: "[null]" }
            Log.d(TAG, "process update suggestion strip:\n" +
                    "raw lm results: ${dmp(lmSuggestions)}\n" +
                    "reweighted lm results: ${dmp(reweightedSuggestions)}\n" +
                    "raw dict results: ${dmp(suggestedWordsDict?.mSuggestedWordInfoList)}}\n" +
                    "filtered dict results: ${dmp(suggestedWordsDictList)}}\n" +
                    "------------\n" +
                    "max word lm: ${dmpw(maxWord)}}\n" +
                    "max word dict: ${dmpw(maxWordDict)}}\n"
            )
        }


        return suggestedWords
    }

    /**
     * Every suggestion in the case you're typing in (see [org.futo.inputmethod.latin.tap.CaseRules]).
     * Words are matched without case; this only changes how they're shown and applied.
     */
    private fun applyTypingCase(results: SuggestionResults, typedWord: String, capsMode: Int, autoCap: Boolean): SuggestionResults {
        val style = org.futo.inputmethod.latin.tap.CaseRules.style(typedWord,
            capsLocked = capsMode == WordComposer.CAPS_MODE_MANUAL_SHIFT_LOCKED || capsMode == WordComposer.CAPS_MODE_AUTO_SHIFT_LOCKED,
            shifted = capsMode == WordComposer.CAPS_MODE_MANUAL_SHIFTED || capsMode == WordComposer.CAPS_MODE_AUTO_SHIFTED,
            autoCap = autoCap)
        val knownCaps = { w: String -> dictionaryFacilitator.isKnownAllCaps(w) }
        val changed = results.mapNotNull { info ->
            val w = org.futo.inputmethod.latin.tap.CaseRules.apply(info.mWord, style, knownCaps)
            if(w == info.mWord) null else info to w
        }
        if(changed.isEmpty()) return results
        // Changed in place (duplicates like "DONT"/"dont" are merged later, keeping the stronger)
        results.removeAll(changed.map { it.first }.toSet())
        for((info, w) in changed) {
            results.add(SuggestedWordInfo(w, info.mPrevWordsContext, info.mScore, info.mKindAndFlags, info.mSourceDict,
                info.mIndexOfTouchPointOfSecondWord, info.mAutoCommitFirstWordConfidence).also {
                it.mOriginatesFromTransformerLM = info.mOriginatesFromTransformerLM
                it.mOriginatesFromSwipeModel = info.mOriginatesFromSwipeModel
            })
        }
        return results
    }

    /** The typed word that [addNumberRowFix] last added a correction for */
    @Volatile private var numberRowFixFor: String? = null

    private fun top(results: SuggestionResults) = results.maxOfOrNull { it.mScore } ?: 0

    /** The fix becomes the middle suggestion: what space applies (undone by backspace) */
    private fun addAsAutocorrection(results: SuggestionResults, word: String) {
        results.add(SuggestedWordInfo(word, "", maxOf(top(results), 0) + 3,
            SuggestedWordInfo.KIND_WHITELIST or SuggestedWordInfo.KIND_FLAG_APPROPRIATE_FOR_AUTO_CORRECTION,
            null, 0, 0))
    }

    /** "howd" -> "how'd" (see [org.futo.inputmethod.latin.tap.ApostropheFix]) */
    private fun addApostropheFix(results: SuggestionResults, typedWord: String, sentenceSoFar: String,
                                 dictWords: List<SuggestedWordInfo>): Boolean {
        if(typedWord.length < 2 || !typedWord.all { it.isLetter() }) return false
        return try {
            if(inputLogic.mWordComposer.isAttachedToNonWord) return false
            if(RomanUrdu.isMostlyRomanUrdu("$sentenceSoFar $typedWord")) return false
            // Typed is a word already ("hows", "ill", "were"): nothing to fix
            if(dictionaryFacilitator.isValidSpellingWord(typedWord) || dictionaryFacilitator.isValidSpellingWord(typedWord.lowercase())) return false
            if(dictWords.any { it.mWord.equals(typedWord, ignoreCase = true) }) return false
            val fix = org.futo.inputmethod.latin.tap.ApostropheFix.find(typedWord,
                { dictionaryFacilitator.isValidSpellingWord(it) }, { dictionaryFacilitator.getFrequency(it) }) ?: return false
            addAsAutocorrection(results, fix)
            true
        } catch(e: Exception) {
            Log.w(TAG, "Apostrophe fix failed", e); false
        }
    }

    /** "deepd8ve" -> "deep dive" (see [org.futo.inputmethod.latin.tap.NumberRowSlip]) */
    private fun addNumberRowFix(results: SuggestionResults, typedWord: String): Boolean {
        numberRowFixFor = null
        if(!org.futo.inputmethod.latin.tap.NumberRowSlip.applies(typedWord)) return false
        return try {
            if(inputLogic.mWordComposer.isAttachedToNonWord) return false
            // A word with digits you've typed and kept before ("h3llo" on purpose), or a real one
            val memory = PersonalisationStore.memory
            if(maxOf(memory.count(typedWord), memory.count(typedWord.lowercase())) >= 1) return false
            if(dictionaryFacilitator.isValidSpellingWord(typedWord)) return false
            val map = org.futo.inputmethod.latin.tap.NumberRowSlip.lettersBelow(keyboardSwitcher.keyboard)
            val fix = org.futo.inputmethod.latin.tap.NumberRowSlip.correction(typedWord, map,
                { dictionaryFacilitator.isValidSpellingWord(it) }, { dictionaryFacilitator.getFrequency(it) }) ?: return false
            addAsAutocorrection(results, fix)
            numberRowFixFor = typedWord
            true
        } catch(e: Exception) {
            Log.w(TAG, "Number row fix failed", e); false
        }
    }

    /**
     * Autocorrect only changes a word into a known word: from the dictionary, one you've typed,
     * Roman Urdu you use, or our two-word fixes. The typing model alone can make up words
     * ("deepd8ve" became "deprivive"); those stay suggestions.
     */
    private fun topIsKnownWord(results: SuggestionResults, dictWords: List<SuggestedWordInfo>): Boolean {
        val top = results.firstOrNull() ?: return true
        val w = top.mWord
        if (w.contains(' ') || top.isKindOf(SuggestedWordInfo.KIND_WHITELIST)) return true
        if (!top.mOriginatesFromTransformerLM) return true
        if (dictWords.any { it.mWord.equals(w, ignoreCase = true) }) return true
        if (dictionaryFacilitator.isValidSpellingWord(w) || dictionaryFacilitator.isValidSpellingWord(w.lowercase())) return true
        val memory = PersonalisationStore.memory
        if (maxOf(memory.count(w), memory.count(w.lowercase())) >= 1) return true
        if (PersonalisationStore.urduVocab.knows(w)) return true
        return false
    }

    /**
     * Words you've kept as typed (wtf, nah, tryna...) aren't autocorrected, unless you accept the
     * correction more often ("im" -> "I'm" keeps working). See [InputRules.protectSlang].
     */
    private fun isYourSlang(typedWord: String, results: SuggestionResults): Boolean {
        if (typedWord.length < 2) return false
        val memory = PersonalisationStore.memory
        val typedCount = maxOf(memory.count(typedWord), memory.count(typedWord.lowercase()))
        if (typedCount < org.futo.inputmethod.latin.tap.InputRules.MIN_KEPT) return false
        val correction = results.firstOrNull { !it.mWord.equals(typedWord, ignoreCase = true) }?.mWord ?: return false
        val correctionCount = maxOf(memory.count(correction), memory.count(correction.lowercase()))
        return org.futo.inputmethod.latin.tap.InputRules.protectSlang(typedCount, correctionCount)
                || org.futo.inputmethod.latin.tap.InputRules.keptByHabit(typedCount, memory.correctedCount(typedWord))
    }

    /**
     * "hellobthere" -> "hello there": a letter above the space bar typed instead of space. When
     * the typed word isn't a word but splits into two at such a letter, the two words become
     * the autocorrection (still only applied if autocorrect is on; undo with backspace as usual).
     */
    private fun addMissedSpaceSplit(results: SuggestionResults, typedWord: String, sentenceSoFar: String,
                                    values: PredictionInputValues, dictWords: List<SuggestedWordInfo>) {
        if(typedWord.length < 4) return
        try {
            // Not for commands/tags ("$wa") or in search, URL and email-address fields
            if(inputLogic.mWordComposer.isAttachedToNonWord) return
            if(!org.futo.inputmethod.latin.tap.InputRules.allowsSplits(org.futo.inputmethod.latin.tap.TapRecording.currentField())) return
            if(RomanUrdu.isMostlyRomanUrdu("$sentenceSoFar $typedWord")) return
            if(PersonalisationStore.urduVocab.knows(typedWord)) return
            // Words you've typed and kept before ("tryna", "usenet") are never split
            if(maxOf(PersonalisationStore.memory.count(typedWord), PersonalisationStore.memory.count(typedWord.lowercase())) >= 2) return
            // "indian" is a word: the dictionary has it as "Indian"
            if(dictionaryFacilitator.isValidSpellingWord(typedWord.replaceFirstChar { it.uppercaseChar() })) return
            // Already a suggestion as typed ("about", "anything"): it's a word, not two. The phone's
            // word check alone missed these ("about" was offered as "a out" every time)
            if(results.any { it.mWord.equals(typedWord, ignoreCase = true) }) return
            if(dictionaryFacilitator.isValidSpellingWord(typedWord.lowercase())) return
            val keyboard = keyboardSwitcher.keyboard
            val letters = org.futo.inputmethod.latin.tap.MissedSpaceSplit.splitLetters(keyboard)
            val top = results.maxOfOrNull { it.mScore } ?: 0
            val prev = sentenceSoFar.trim().split(' ').lastOrNull { it.isNotBlank() }
            var split = org.futo.inputmethod.latin.tap.MissedSpaceSplit.bestSplit(typedWord, letters) {
                dictionaryFacilitator.isValidSpellingWord(it)
            }
            if (split != null && split.startsWith("i ", ignoreCase = true)) {
                // "inlove": "in love" after "i'm", otherwise "i love" with "in love" beside it
                org.futo.inputmethod.latin.tap.MissedSpaceSplit.inReading(typedWord) { dictionaryFacilitator.isValidSpellingWord(it) }?.let { other ->
                    val shown = if (org.futo.inputmethod.latin.tap.MissedSpaceSplit.prefersIn(prev)) split.also { split = other } else other
                    results.add(SuggestedWordInfo(shown!!, "", top - 1, SuggestedWordInfo.KIND_CORRECTION, null, 0, 0))
                }
            }
            if (split != null) {
                // Autocorrect only when both words are common ("use et", "wat hint", "dooms
                // rolling" were wrong): otherwise just offer it
                val common = split.split(' ').all { w ->
                    w.length == 1 || dictionaryFacilitator.getFrequency(w) >= MIN_SPLIT_WORD_FREQUENCY
                }
                // Still the start of a real word ("autocorr"): only offered, below the full word
                val stillTyping = try { dictionaryFacilitator.getValidNextCodePoints(values.composedData).isNotEmpty() } catch (e: Exception) { false }
                if (common && !stillTyping) {
                    results.add(SuggestedWordInfo(split, "", maxOf(top, 0) + 1,
                        SuggestedWordInfo.KIND_WHITELIST or SuggestedWordInfo.KIND_FLAG_APPROPRIATE_FOR_AUTO_CORRECTION,
                        null, 0, 0))
                } else {
                    results.add(SuggestedWordInfo(split, "", top - 1, SuggestedWordInfo.KIND_CORRECTION, null, 0, 0))
                }
                return
            }
            if (keyboard == null) return
            // Mistakes in both words too ("helobthre"): correct each half with the dictionary
            val engine = SplitEngine(typedWord, values.composedData, keyboard)
            // The keyboard already searched the whole word for the suggestion bar: reuse it
            val single = dictWords.sortedByDescending { it.mScore }.map { it.mWord }.takeIf { it.isNotEmpty() }
            val t0 = System.nanoTime()
            val fuzzy = try {
                org.futo.inputmethod.latin.tap.FuzzySplit.find(typedWord, letters, engine, prev, single)
            } finally {
                org.futo.inputmethod.latin.xlm.ModelLoadStats.splitCheck((System.nanoTime() - t0) / 1_000_000.0,
                    org.futo.inputmethod.latin.tap.FuzzySplit.lastSearches)
            } ?: return
            if (fuzzy.autocorrect) {
                results.add(SuggestedWordInfo(fuzzy.text, "", maxOf(top, 0) + 1,
                    SuggestedWordInfo.KIND_WHITELIST or SuggestedWordInfo.KIND_FLAG_APPROPRIATE_FOR_AUTO_CORRECTION,
                    null, 0, 0))
            } else {
                // A close call or not clearly better than one word: offered, never applied by itself
                // Placed right after the top suggestion, so whatever autocorrect would have done stays
                results.add(SuggestedWordInfo(fuzzy.text, "", top - 1, SuggestedWordInfo.KIND_CORRECTION, null, 0, 0))
                fuzzy.alternative?.let {
                    results.add(SuggestedWordInfo(it, "", top - 2, SuggestedWordInfo.KIND_CORRECTION, null, 0, 0))
                }
            }
        } catch(e: Exception) {
            Log.w(TAG, "Missed-space check failed", e)
        }
    }

    /**
     * "eve ing" -> "evening": the space bar hit instead of a letter above it (see [WordMerge]).
     * The joined word replaces both pieces when chosen or autocorrected; InputLogic applies it.
     */
    private fun addWordMerge(results: SuggestionResults, typedWord: String, values: PredictionInputValues,
                             protectTyped: Boolean, dictWords: List<SuggestedWordInfo>) {
        org.futo.inputmethod.latin.tap.WordMerge.pending = null
        if(typedWord.isEmpty() || protectTyped) return
        try {
            if(inputLogic.mWordComposer.isAttachedToNonWord || inputLogic.mWordComposer.isResumed) return
            if(!org.futo.inputmethod.latin.tap.InputRules.allowsSplits(org.futo.inputmethod.latin.tap.TapRecording.currentField())) return
            val text = values.ngramContext.fullContext
            if(text.isEmpty()) return
            val lastLine = text.substring(text.lastIndexOf('\n') + 1)
            if(RomanUrdu.isMostlyRomanUrdu(lastLine) || PersonalisationStore.urduVocab.knows(typedWord)) return
            val memory = PersonalisationStore.memory
            val typedIsWord = dictionaryFacilitator.isValidSpellingWord(typedWord)
                    || dictionaryFacilitator.isValidSpellingWord(typedWord.lowercase())
                    // "ive" is "I've": a word, not the end of "restive"
                    || dictWords.any { it.mWord.replace("'", "").equals(typedWord, ignoreCase = true) }
                    || maxOf(memory.count(typedWord), memory.count(typedWord.lowercase())) >= 2
            val letters = org.futo.inputmethod.latin.tap.MissedSpaceSplit.splitLetters(keyboardSwitcher.keyboard)
            val c = org.futo.inputmethod.latin.tap.WordMerge.find(lastLine, typedWord, letters,
                { dictionaryFacilitator.isValidSpellingWord(it) }, { dictionaryFacilitator.getFrequency(it) },
                typedIsWord, dictWords.sortedByDescending { it.mScore }.map { it.mWord }) ?: return
            val top = results.maxOfOrNull { it.mScore } ?: 0
            if(c.autocorrect) {
                results.add(SuggestedWordInfo(c.merged, "", maxOf(top, 0) + 2,
                    SuggestedWordInfo.KIND_WHITELIST or SuggestedWordInfo.KIND_FLAG_APPROPRIATE_FOR_AUTO_CORRECTION,
                    null, 0, 0))
            } else {
                results.add(SuggestedWordInfo(c.merged, "", top - 1, SuggestedWordInfo.KIND_CORRECTION, null, 0, 0))
            }
            org.futo.inputmethod.latin.tap.WordMerge.pending = c
        } catch(e: Exception) {
            Log.w(TAG, "Word merge check failed", e)
        }
    }

    /** The dictionary engine for [FuzzySplit], using where you actually tapped each letter. */
    private inner class SplitEngine(
        private val typed: String,
        private val composed: org.futo.inputmethod.latin.common.ComposedData,
        private val keyboard: org.futo.inputmethod.keyboard.Keyboard,
    ) : org.futo.inputmethod.latin.tap.FuzzySplit.Engine {
        private val settingsForSuggestion = org.futo.inputmethod.latin.settings.SettingsValuesForSuggestion(
            settings.current?.mBlockPotentiallyOffensive ?: true, false)
        private val xs: IntArray
        private val ys: IntArray
        init {
            val p = composed.mInputPointers
            val cps = org.futo.inputmethod.latin.common.StringUtils.toCodePointArray(typed)
            if (p.pointerSize == cps.size && typed.length == cps.size) {
                xs = p.xCoordinates.copyOf(cps.size); ys = p.yCoordinates.copyOf(cps.size)
            } else {
                // No tap positions (e.g. a word picked up again later): use the key centres
                val c = keyboard.getCoordinates(cps)
                xs = IntArray(cps.size) { org.futo.inputmethod.latin.common.CoordinateUtils.xFromArray(c, it) }
                ys = IntArray(cps.size) { org.futo.inputmethod.latin.common.CoordinateUtils.yFromArray(c, it) }
            }
        }

        override fun suggest(start: Int, end: Int, previousWord: String?): List<String> {
            val pointers = org.futo.inputmethod.latin.common.InputPointers(end - start)
            for (i in start until end) pointers.addPointer(xs[i], ys[i], 0, 0)
            val part = org.futo.inputmethod.latin.common.ComposedData(pointers, false, typed.substring(start, end))
            val ctx = if (previousWord == null) NgramContext.EMPTY_PREV_WORDS_INFO
                else NgramContext(NgramContext.WordInfo(previousWord))
            return dictionaryFacilitator.getSuggestionResults(part, ctx, keyboard, settingsForSuggestion,
                SPLIT_SESSION_ID, SuggestedWords.INPUT_STYLE_TYPING).map { it.mWord }
        }

        override fun isWord(word: String) = dictionaryFacilitator.isValidSpellingWord(word)
        override fun frequency(word: String) = dictionaryFacilitator.getFrequency(word)
        override fun couldContinue() = try { dictionaryFacilitator.getValidNextCodePoints(composed).isNotEmpty() } catch (e: Exception) { false }
    }

    /**
     * Instant learning (Stage 2.7) and Roman Urdu vocabulary (Stage 2.3): adds words the user
     * typed recently to the suggestion strip without waiting for model training. These are
     * never ranked first while a word is being typed, so they can't trigger autocorrect.
     */
    private fun addInstantSuggestions(
        results: SuggestionResults,
        typedWord: String,
        sentenceSoFar: String,
        protectTyped: Boolean
    ) {
        val urdu = RomanUrdu.isMostlyRomanUrdu("$sentenceSoFar $typedWord")
        val memory = if(urdu) PersonalisationStore.urduMemory else PersonalisationStore.memory
        val existing = results.map { it.mWord.lowercase() }.toHashSet()
        val scores = results.map { it.mScore }.sortedDescending()
        val top = scores.firstOrNull() ?: 1000
        val second = scores.getOrNull(1) ?: (top - 1)

        fun add(word: String, score: Int) {
            if(word.lowercase() in existing) return
            existing.add(word.lowercase())
            results.add(SuggestedWordInfo(word, "", score,
                SuggestedWordInfo.KIND_PREDICTION, null, 0, 0))
        }

        if(protectTyped) {
            // Keep exactly what was typed as the top choice, autocorrect is disabled for it
            results.add(SuggestedWordInfo(typedWord, "", top + 1,
                SuggestedWordInfo.KIND_TYPED, null, 0, 0))
            existing.add(typedWord.lowercase())
        }

        if(typedWord.isEmpty()) {
            val prev = sentenceSoFar.trim().split(' ').lastOrNull { it.isNotBlank() } ?: return
            memory.nextWords(prev, limit = 2, minCount = if(urdu) 2 else 3).forEachIndexed { i, (w, count) ->
                // Strong habits can take the top slot when predicting the next word
                val score = if(count >= 6 && i == 0) top + 1 else second - 1 - i
                add(w, score)
            }
        } else {
            // Roman Urdu: the spelling you use most of this word ("nhi" -> "nahi"), offered, never applied
            if (urdu) PersonalisationStore.urduVocab.preferredSpelling(typedWord)?.let { add(it, second - 1) }
            val completions = if(urdu) {
                PersonalisationStore.urduVocab.completions(typedWord, 2)
            } else {
                memory.completions(typedWord, 2).map { it.first }
            }
            completions.forEachIndexed { i, w -> add(w, second - 1 - i) }
        }
    }

    public suspend fun destroyModel() = withContext(languageModelScope) {
        if(BuildConfig.DEBUG) Log.d(TAG, "destroyModel called")
        // Closed and forgotten in one step on the model's thread: a load can't slip in between
        // (it would load the old model again and leave it in memory, unreachable)
        val m = languageModel
        languageModel = null
        m?.closeInternalLocked()
    }

    public fun close() {
        userDictionary.unregister()
    }


    public fun launchProcessor() = lifecycleScope.launch {
        if(BuildConfig.DEBUG) Log.d(TAG, "Starting processor")
        launch {
            withContext(Dispatchers.Default) {
                TrainingWorkerStatus.lmRequest.collect {
                    if (it == LanguageModelFacilitatorRequest.ResetModel) {
                        if(BuildConfig.DEBUG) Log.d(TAG, "ResetModel event received, destroying model")
                        destroyModel()
                    }
                }
            }
        }

        launch {
            withContext(Dispatchers.Default) {
                ModelPaths.modelOptionsUpdated.collect {
                    if(BuildConfig.DEBUG) Log.d(TAG, "ModelPaths options updated, destroying model")
                    skipLanguage = null
                    destroyModel()
                }
            }
        }
    }

    public fun shouldPassThroughToLegacy(): Boolean = when {
        (!settings.current.mTransformerPredictionEnabled) -> true
        (dictionaryFacilitator.primaryLocale.language == skipLanguage) -> true
        (transformerDisabled) -> true
        else -> false
    }

    // This method should return null if transformer is disabled by settings or locale
    var prevAcceptedLayout: Keyboard? = null
    var prevAcceptedLayoutResult = false
    fun makePredictionInputValues(inputStyle: Int): PredictionInputValues? {
        if(shouldPassThroughToLegacy()) return null

        if(inputStyle == SuggestedWords.INPUT_STYLE_TAIL_BATCH
            || inputStyle == SuggestedWords.INPUT_STYLE_UPDATE_BATCH) return null

        val settingsValues = settings.current
        if (!settingsValues.needsToLookupSuggestions()) {
            return null
        }

        if(settingsValues.mInputAttributes.mIsEmailField) return null

        if(!inputLogic.mConnection.isConnected) return null

        try {
            val wordComposer = inputLogic.mWordComposer
            val ngramContext = inputLogic.getNgramContextFromNthPreviousWordForSuggestion(
                settingsValues.mSpacingAndPunctuations,
                2
            )

            if(wordComposer.isComposingWord
                && !context.getSetting(AllowTransformerOnNonQWERTYLayouts)
            ) {
                // Check we are on a supported layout
                if(prevAcceptedLayout != keyboardSwitcher.keyboard) {
                    if(keyboardSwitcher.keyboard?.mId?.mKeyboardLayoutSetName == "qwerty") {
                        prevAcceptedLayoutResult = true
                    } else {
                        val letters = keyboardSwitcher.keyboard?.sortedKeys?.filter {
                            settingsValues.isWordCodePoint(it.code) && it.code != '\''.code
                        }?.sortedBy {
                            it.x + 10000 * it.y
                        }?.joinToString(separator = "") { it.label.lowercase() } ?: ""

                        prevAcceptedLayoutResult = letters == "qwertyuiopasdfghjklzxcvbnm"
                    }
                }

                if(prevAcceptedLayoutResult == false)
                    return null
            }

            // While typing a word: the mode it was started in; before a word: the keyboard's now
            val capsMode = if(wordComposer.isComposingWord) wordComposer.capitalizedMode
                else inputLogic.getActualCapsMode(settingsValues, keyboardSwitcher.keyboardShiftMode)
            val values = PredictionInputValues(
                wordComposer.composedDataSnapshot,
                ngramContext,
                inputStyle,
                ++currentSequenceId,
                capsMode
            )

            return values
        } catch(e: Exception) {
            if(e is CancellationException) throw e

            if(BuildConfig.DEBUG) Log.d(TAG, "Failed to get context, composed data snapshot, etc: $e")
            e.printStackTrace()
        }

        return null
    }

    private val trainingEnabled: Boolean
        get() = context.getSetting(USE_TRANSFORMER_FINETUNING)

    public fun addToHistory(
        word: String,
        wasAutoCapitalized: Boolean,
        ngramContext: NgramContext,
        timeStampInSeconds: Long,
        blockPotentiallyOffensive: Boolean,
        importance: Int
    ) {
        if(!trainingEnabled) return
        if(settings.current?.mInputAttributes?.mNoLearning != false) return

        // Only skip when several languages are enabled and the text looks like another one.
        // (Previously this also silently dropped everything until the model had loaded.)
        val primary = dictionaryFacilitator.primaryLocale
        if(dictionaryFacilitator.locales.size > 1
            && dictionaryFacilitator.mostConfidentLocale?.language != primary?.language) return

        val wordCtx = ngramContext.fullContext.trim().lines().lastOrNull() ?: ""
        var committedNgramCtx = ngramContext.extractPrevWordsContext().replace(NgramContext.BEGINNING_OF_SENTENCE_TAG, " ").trim();
        if(committedNgramCtx.isEmpty()) {
            committedNgramCtx = " "
        }

        val key = committedNgramCtx.trim() + " " + word.trim()
        val isRomanUrdu = RomanUrdu.isMostlyRomanUrdu(wordCtx)
        val locale = primary?.language ?: "en"

        val lastIdx = wordCtx.lastIndexOf(committedNgramCtx)
        var misspelledWord = if(lastIdx == -1) "" else wordCtx.substring(lastIdx + committedNgramCtx.length)
        val extractionOk = lastIdx != -1 && !(misspelledWord.isNotBlank() && (!(misspelledWord.startsWith(" ") || committedNgramCtx == " ") || misspelledWord.endsWith(" ") || misspelledWord.trim().contains(" ")))

        val ctxBeforeWord = if(extractionOk) {
            wordCtx.dropLast(misspelledWord.length)
        } else {
            // Fallback instead of silently dropping the word: learn it as a prediction
            // using whatever context we have.
            misspelledWord = ""
            val idx = wordCtx.lastIndexOf(word.trim())
            if(idx > 0) wordCtx.substring(0, idx) else committedNgramCtx
        }

        val logToAdd = HistoryLogForTraining(
            key,
            ctxBeforeWord,
            committedNgramCtx,
            misspelledWord.trim().ifBlank { null },
            word,
            importance,
            locale,
            timeStampInSeconds,
            isRomanUrdu
        )

        PersonalisationStore.add(context, logToAdd)
    }

    public fun unlearnFromHistory(
        word: String,
        ngramContext: NgramContext,
        timeStampInSeconds: Long,
        eventType: Int
    ) {
        if(!trainingEnabled) return

        var committedNgramCtx = ngramContext.extractPrevWordsContext().replace(NgramContext.BEGINNING_OF_SENTENCE_TAG, " ").trim();
        if(committedNgramCtx.isEmpty()) {
            committedNgramCtx = " "
        }

        val keyToSearch = committedNgramCtx.trim() + " " + word.trim()
        val removed = PersonalisationStore.removeLast(context, keyToSearch)

        // Backspace undid an autocorrection: remember that what was typed was intended.
        if(eventType == Constants.EVENT_REVERT && removed?.misspelledWord != null) {
            PersonalisationStore.add(context, removed.copy(
                key = committedNgramCtx.trim() + " " + removed.misspelledWord.trim(),
                committedWord = removed.misspelledWord.trim(),
                importance = Importance.REVERTED_AUTOCORRECT,
                timeStamp = timeStampInSeconds
            ))
        }
    }

    public fun saveHistoryLog() {
        PersonalisationStore.flush(context)
    }

    public fun loadHistoryLog() {
        // Decrypting the history can take a moment; keep it off the main thread
        lifecycleScope.launch(Dispatchers.IO) {
            PersonalisationStore.ensureLoaded(context)
        }
    }

    public fun onStartInput() {
        transformerDisabled = false
        numConsecutiveTimeouts = 0
    }

    public fun isTransformerDisabled(): Boolean = transformerDisabled

    /**
     * The currently loaded typing model, for live grammar checking. Returns null when the
     * transformer is disabled, the model isn't loaded yet, or it's for a different language.
     */
    public fun getLanguageModelForGrammar(): LanguageModel? {
        if(shouldPassThroughToLegacy()) return null
        val model = languageModel ?: return null
        if(model.locale.language != dictionaryFacilitator.primaryLocale?.language) return null
        return model
    }
}