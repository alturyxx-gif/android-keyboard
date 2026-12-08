package org.futo.inputmethod.latin

import android.content.Context
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.datastore.preferences.core.booleanPreferencesKey
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.futo.inputmethod.keyboard.Key
import org.futo.inputmethod.keyboard.Keyboard
import org.futo.inputmethod.keyboard.internal.isAlphabet
import org.futo.inputmethod.latin.common.ComposedData
import org.futo.inputmethod.latin.common.InputPointers
import org.futo.inputmethod.latin.settings.Settings
import org.futo.inputmethod.latin.settings.SettingsValues
import org.futo.inputmethod.latin.settings.SettingsValuesForSuggestion
import org.futo.inputmethod.latin.uix.SettingsKey
import org.futo.inputmethod.latin.uix.getSetting
import org.futo.ml.inference.SwipeDecoder
import org.futo.inputmethod.latin.swipe.SwipeCapture
import org.futo.inputmethod.latin.swipe.SwipeDiagnostics
import org.futo.inputmethod.latin.swipe.SwipeKeys
import org.futo.inputmethod.latin.swipe.SwipeModelFrame
import org.futo.inputmethod.latin.swipe.SwipePath
import org.futo.inputmethod.latin.swipe.SwipeRecording
import org.futo.inputmethod.latin.swipe.SwipeRecordingEnabled
import org.futo.inputmethod.latin.swipe.SwipeLayoutMatch
import java.io.File
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

internal const val ENCODER_ASSET = "futo-swipe/honorable_sturgeon/model_fp32.pte"
internal const val ENGLISH_LM_ASSET = "futo-swipe/chosen_planarian/context_lm.pte"
internal const val ENGLISH_LM_VOCAB_ASSET = "futo-swipe/chosen_planarian/vocab.txt"
internal const val ENGLISH_DECODER_ASSET = "futo-swipe/magic_macaw/model_fp32.pte"
private const val SCORING_ASSET = "futo-swipe/scoring.json"

@Serializable
data class Input(
    val x: Float,
    val y: Float,
    val t: Float
)

@Serializable
data class Inputs(val data: List<Input>)

internal fun getKeyXY(key: Key, keyboard: Keyboard): Pair<Float, Float> {
    var xMid = key.drawX + key.drawWidth/2.0f
    var yMid = key.y + key.verticalGap/2.0f + key.height/2.0f

    xMid /= keyboard.mBaseWidth
    yMid *= (1.0f / (keyboard.mBaseHeight - keyboard.mPadding.bottom)) * (4.0f / 3.0f)

    return xMid to yMid
}

internal fun getKeyYBottom(key: Key, keyboard: Keyboard): Float =
    (key.y + key.verticalGap + key.height) *
            ((1.0f / (keyboard.mBaseHeight - keyboard.mPadding.bottom)) * (4.0f / 3.0f))


val Key.swipeCode: Int get() = swipeCodeOverride ?: code

data class LayoutInfoForModel(
    val letters: String,
    val xs: List<Float>,
    val ys: List<Float>,
    val decoder: String,
    val lm: String,
    val sx: Float, val sy: Float,
    val ox: Float, val oy: Float,
) {
    companion object {
        val DEFAULT = LayoutInfoForModel(
            letters = "",
            xs = emptyList(),
            ys = emptyList(),
            decoder = "",
            lm = "",
            sx = 1.0f, sy = 1.0f,
            ox = 0.0f, oy = 0.0f
        )

        @JvmStatic
        fun buildLayoutInfo(context: Context, keyboard: Keyboard, settingsValues: SettingsValues): LayoutInfoForModel? =
            (context.getSetting(SwipeSpecialDecoderSetting).let {
                if(it) SpecialDecoder.matchLayout(keyboard, settingsValues)
                else { SwipeDiagnostics.refinerMatch.value = "Off: turned off in developer settings"; null }
            } ?: run {
                val keys = keyboard.sortedKeys
                    .filter { settingsValues.isWordCodePoint(it.swipeCode) && !Character.isDigit(it.swipeCode) }
                    .sortedBy { it.swipeCode }
                    .distinctBy { it.swipeCode } // The engine currently can't handle letters existing multiple times. Sorry custom layouts!
                val letters = keys.joinToString(separator="") { Character.toString(Character.toLowerCase(it.swipeCode)) }

                // Guard against non-alphabet keyboards
                if(!keyboard.mId.mElement.kind.isAlphabet || letters.length < 6) return@run null

                val positions = keys.map { getKeyXY(it, keyboard) }

                val yScale = 1.0f / (keys.maxOf { getKeyYBottom(it, keyboard) }.coerceAtLeast(1.0f))

                val xs = positions.map { it.first }
                val ys = positions.map { it.second * yScale }

                return@run LayoutInfoForModel(
                    letters = letters,
                    xs = xs, ys = ys,
                    sx = 1.0f, sy = yScale,
                    ox = 0.0f, oy = 0.0f,
                    decoder = "",
                    lm = SpecialContextLM.match(settingsValues),
                )
            }).let {
                if(!context.getSetting(SwipeLanguageModelSetting)) {
                    it?.copy(lm="")
                } else {
                    it
                }
            }
    }
}

private class SpecialContextLM private constructor(
    val language: String,
    val asset: String
) {
    companion object {
        private val contextLMs = listOf(
            SpecialContextLM("en", ENGLISH_LM_ASSET)
        )

        fun match(settingsValues: SettingsValues): String {
            if(settingsValues.mMultilingualLocales.isNotEmpty()) return ""

            return contextLMs.firstOrNull { it.language == settingsValues.mLocale.language }?.asset ?: ""
        }
    }
}

private class SpecialDecoder private constructor(
    val asset: String,

    val language: String,
    val layoutLetters: String,

    // These are normalized such that the lowest value is always 0, and highest value is always 1
    val layoutXs: List<Float>,
    val layoutYs: List<Float>,

    val xOffset: Float,
    val xScale: Float,
    val yOffset: Float,
    val yScale: Float
) {
    val maxXDeviation = xScale * 0.1
    val maxYDeviation = yScale * 0.1

    companion object {
        private val specialDecoders = listOf(
            SpecialDecoder(
                asset = ENGLISH_DECODER_ASSET,
                language = "en",
                layoutLetters = "abcdefghijklmnopqrstuvwxyz",
                layoutXs = listOf(0.055555555555555566f, 0.611111111111111f, 0.38888888888888895f, 0.2777777777777778f, 0.22222222222222227f, 0.38888888888888895f, 0.5000000000000001f, 0.611111111111111f, 0.7777777777777778f, 0.7222222222222222f, 0.8333333333333334f, 0.9444444444444445f, 0.8333333333333334f, 0.7222222222222222f, 0.888888888888889f, 1.0f, 0.0f, 0.33333333333333337f, 0.1666666666666667f, 0.44444444444444453f, 0.6666666666666667f, 0.5000000000000001f, 0.11111111111111112f, 0.2777777777777778f, 0.5555555555555556f, 0.1666666666666667f),
                layoutYs = listOf(0.5f, 1.0f, 1.0f, 0.5f, 0.0f, 0.5f, 0.5f, 0.5f, 0.0f, 0.5f, 0.5f, 0.5f, 1.0f, 1.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.5f, 0.0f, 0.0f, 1.0f, 0.0f, 1.0f, 0.0f, 1.0f),
                xOffset = 0.05f,
                xScale = 0.8999999999999999f,
                yOffset = 0.1667f,
                yScale = 0.6666000000000001f,
            )
        )

        internal fun matchLayout(keyboard: Keyboard, settingsValues: SettingsValues): LayoutInfoForModel? {
            if(settingsValues.mMultilingualLocales.isNotEmpty()) {
                SwipeDiagnostics.refinerMatch.value = "Off: several languages are enabled at once"
                return null
            }
            SwipeDiagnostics.refinerMatch.value = "Off: no refiner for ${keyboard.mId.mLocale.language}"

            val keys = keyboard.sortedKeys.associate { Character.toLowerCase(it.swipeCode) to it }

            return specialDecoders.firstNotNullOfOrNull { decoder ->
                if(keyboard.mId.mLocale.language != decoder.language) return@firstNotNullOfOrNull null

                // In case the layout has multiple repeated instances of the same letter, let's forget
                // about using a special decoder, since this should never occur in a regular layout.
                if(decoder.layoutLetters.any { letter -> keyboard.sortedKeys.count { key ->
                        Character.toLowerCase(key.swipeCode) == letter.code
                } > 1}) {
                    SwipeDiagnostics.refinerMatch.value = "Off: the layout has repeated letter keys"
                    return@firstNotNullOfOrNull null
                }

                // Make sure the letters are a perfect match!
                val expectedLayoutLetters = decoder.layoutLetters.map { it.code }.toSortedSet()
                val ourLayoutLetters = keys.keys.filter { !Character.isDigit(it) && settingsValues.isWordCodePoint(it) }.toSortedSet()
                if(expectedLayoutLetters != ourLayoutLetters) {
                    SwipeDiagnostics.refinerMatch.value = "Off: the layout's letters aren't a-z"
                    return@firstNotNullOfOrNull null
                }

                val relevantKeysN = decoder.layoutLetters.map { keys[it.code] }
                if(relevantKeysN.any { it == null }) return@firstNotNullOfOrNull null
                val relevantKeys = relevantKeysN.filterNotNull()
                val positionsNotNormalized = relevantKeys.map { getKeyXY(it, keyboard) }

                val match = SwipeLayoutMatch.compare(
                    decoder.layoutLetters, decoder.layoutXs, decoder.layoutYs,
                    decoder.maxXDeviation.toFloat(), decoder.maxYDeviation.toFloat(),
                    positionsNotNormalized
                )
                SwipeDiagnostics.refinerMatch.value = match.reason
                if(!match.matches) return@firstNotNullOfOrNull null

                val offsetX = match.offsetX
                val offsetY = match.offsetY
                val scaleX = match.scaleX
                val scaleY = match.scaleY

                val dsx = decoder.xScale / scaleX
                val dsy = decoder.yScale / scaleY
                val dox = decoder.xOffset - offsetX * dsx
                val doy = decoder.yOffset - offsetY * dsy
                LayoutInfoForModel(
                    decoder = decoder.asset,
                    letters = decoder.layoutLetters,
                    xs = decoder.layoutXs.map { it * decoder.xScale + decoder.xOffset },
                    ys = decoder.layoutYs.map { it * decoder.yScale + decoder.yOffset },
                    sx = dsx, sy = dsy, ox = dox, oy = doy,
                    lm = SpecialContextLM.match(settingsValues),
                )
            }
        }
    }
}

val LegacySwipeSetting = SettingsKey(booleanPreferencesKey("swipe_mode_legacy"), false)
val DisplayTop4Setting = SettingsKey(booleanPreferencesKey("swipe_use_top4_suggestions"), true)

val SwipeSpecialDecoderSetting = SettingsKey(booleanPreferencesKey("__experimental_swipe_special_decoder"), true)
val SwipeLanguageModelSetting = SettingsKey(booleanPreferencesKey("__experimental_swipe_language_model"), true)

@Serializable
data class SwipePoiSer(
    val x: Float, val y: Float, val t: Int
)
@Serializable
data class SwipeSegSer(val data: List<SwipePoiSer>)

class SwipeDecoderDictionary(val context: Context, val locale: Locale) : Dictionary("swipe", locale) {
    companion object {
        const val SWIPE_MODEL = ENCODER_ASSET

        var debugLogUntil: Long = 0L

        /**
         * The keyboard's main typing model, for re-scoring swipes that start a sentence:
         * (text before, candidates) -> log-probability of each candidate. Set by the IME.
         */
        @Volatile var sentenceScorer: (suspend (String, List<String>) -> FloatArray?)? = null
        /** Longest the swipe result waits for the typing model (it's skipped if busy) */
        const val SENTENCE_SCORE_TIMEOUT_MS = 120L

        private var prevKeyboard: Keyboard? = null
        var appliedLayoutInfo: LayoutInfoForModel = LayoutInfoForModel.DEFAULT
            private set

        // for debug info
        val appliedScoring = mutableStateOf(SwipeDecoder.Scoring(0.0f, 0.0f, 0.0f, 0.0f))
        var appliedTries: LongArray? = null
        var appliedTrieWeights by mutableStateOf<FloatArray>(FloatArray(0))

        fun metadataFor(pteAsset: String): String
            = pteAsset.substringBeforeLast('/') + "/metadata.json"

        fun vocabFor(pteAsset: String): String {
            if(pteAsset.isEmpty()) return ""
            return pteAsset.substringBeforeLast('/') + "/vocab.txt"
        }

        @Serializable private data class ModelMetadata(val codename: String)
        private val CodenameParseJson = Json { ignoreUnknownKeys = true }
        fun parseMetadataToGetCodename(content: String): String =
            CodenameParseJson.decodeFromString<ModelMetadata>(content).codename

        private val createdFiles = mutableSetOf<String>()
        fun getFilePath(context: Context, assetName: String): String {
            if(assetName.isEmpty()) return ""

            val assets = context.assets
            val tmpDir = context.codeCacheDir
            val modelFile = File(tmpDir, assetName)

            if (modelFile.exists()) {
                if(assetName in createdFiles) return modelFile.absolutePath

                modelFile.delete()
            }
            modelFile.parentFile?.mkdirs()
            assets.open(assetName).use { inputStream ->
                modelFile.outputStream().use { outputStream ->
                    inputStream.copyTo(outputStream)
                }
            }

            createdFiles.add(assetName)

            if(assetName.endsWith(".pte")) {
                // Ensure metadata is also present
                getFilePath(context, metadataFor(assetName))
            }

            return modelFile.absolutePath
        }


        @JvmStatic
        fun updateKeyboard(keyboard: Keyboard) {
            prevKeyboard = keyboard
        }

        @JvmStatic
        fun canBeUsed(): Boolean {
            val settings = Settings.getInstance().current
            if(!settings.mGestureInputEnabled) {
                Log.d("SwipeDecoderDictionary", "Inactive because gesture input is disabled.")
                return false
            }

            return true
        }
    }

    var decoder: SwipeDecoder? = null
    private var decoderFailed = false

    object BeamValues {
        const val shortBeam = 32
        const val midBeam = 64
        const val highBeam = 300
        const val highestBeam = 300
    }

    // Which encoder file the current decoder was created with (FUTO's or a custom import)
    private var loadedEncoderPath: String? = null
    private var loadedGeneration = -1
    private var usingCustomModel = false
    private var lastLayoutInfo: PendingLayoutInfo? = null

    private fun getOrInitDecoder(): SwipeDecoder {
        // Swipe plan, Stage 6: use the imported custom encoder when chosen
        val customPath = org.futo.inputmethod.latin.swipe.CustomSwipeModel.activePath(context)
        val generation = org.futo.inputmethod.latin.swipe.SwipeModelState.generation
        val wantedPath = customPath ?: getFilePath(context, SWIPE_MODEL)
        decoder?.let { d ->
            if (wantedPath == loadedEncoderPath && generation == loadedGeneration) return d
            try { d.close() } catch (_: Exception) { }
            decoder = null
        }

        val decoder = try {
            SwipeDecoder(encoderPath = wantedPath, beamWidth = BeamValues.highestBeam, useExpansion = false)
        } catch (e: Exception) {
            if (customPath == null) throw e
            // A custom model that won't load must never break swiping: use FUTO's
            Log.e("SwipeDecoderDictionary", "Custom swipe model failed to load, using FUTO's", e)
            SwipeDiagnostics.customModelError.value = "Your custom model failed to load: ${e.message}"
            SwipeDecoder(encoderPath = getFilePath(context, SWIPE_MODEL), beamWidth = BeamValues.highestBeam, useExpansion = false)
                .also { loadedEncoderPath = null; usingCustomModel = false; loadedGeneration = generation; this.decoder = it; reapplyLayout(); return it }
        }

        SwipeDiagnostics.customModelError.value = null
        this.decoder = decoder
        loadedEncoderPath = wantedPath
        loadedGeneration = generation
        usingCustomModel = customPath != null
        reapplyLayout()
        return decoder
    }

    /** After switching encoders, give the new engine the current keyboard again. */
    private fun reapplyLayout() {
        if (pendingLayoutInfo == null) pendingLayoutInfo = lastLayoutInfo
        applyPendingLayoutInfo()
    }

    override fun getNextValidCodePoints(composedData: ComposedData?): ArrayList<Int> {
        return arrayListOf()
    }

    private fun getPredictions(
        composedData: ComposedData,
        ngramContext: NgramContext?
    ): ArrayList<SuggestedWords.SuggestedWordInfo>? {
        if(true) return null

        val decoder = getOrInitDecoder()
        val wordsContext = ngramContext?.fullContext?.split(' ')?.takeLast(10) ?: emptyList()
        decoder.setContext(wordsContext)

        val results = decoder.predictNext()

        //Log.d("SwipeDecoderDictionary", "getPredictions results=${results}")
        val list = ArrayList<SuggestedWords.SuggestedWordInfo>(results.size)
        results.forEach {
            list.add(SuggestedWords.SuggestedWordInfo(
                it.word, "", (it.score * 1000.0f + 10000.0f).toInt(), SuggestedWords.SuggestedWordInfo.KIND_CORRECTION, this, 0, 0
            ).apply {
                mOriginatesFromSwipeModel = true
            })
        }

        return list
    }

    override fun getSuggestions(
        composedData: ComposedData?,
        ngramContext: NgramContext?,
        proximityInfoHandle: Long,
        settingsValuesForSuggestion: SettingsValuesForSuggestion?,
        sessionId: Int,
        weightForLocale: Float,
        inOutWeightOfLangModelVsSpatialModel: FloatArray?
    ): ArrayList<SuggestedWords.SuggestedWordInfo?>? {
        throw UnsupportedOperationException("Use the non-dictionary method instead")
    }

    val whitespaceRegex = Regex("[^\\w']+")
    fun getSuggestions(
        composedData: ComposedData,
        ngramContext: NgramContext?,
        useHighBeam: Boolean,
        trieWeights: FloatArray
    ): ArrayList<SuggestedWords.SuggestedWordInfo>? {
        if(context.getSetting(LegacySwipeSetting) == true) return null

        if(!composedData.mIsBatchMode && composedData.mInputPointers.pointerSize == 0 && composedData.mTypedWord.isEmpty()) {
            return getPredictions(
                composedData,
                ngramContext
            )
        }

        if(!composedData.mIsBatchMode) return null

        val pointers = composedData.mInputPointers
        val segments = pointers.gestureSegments.toList().filter { it.x.length > 0 }

        val count = segments.size
        //Log.d("BatchInputSwipeDecoderDictionary", "total count is $count out of ${pointers.gestureSegments.size}")
        if(count == 0) return null

        val kb = prevKeyboard ?: run {
            Log.e("SwipeDecoderDictionary", "Could not determine keyboard!")
            return null
        }

        val keyboardWidth = kb.mBaseWidth
        val keyboardHeight = kb.mBaseHeight - kb.mPadding.bottom

        val earliestTime = segments[0].t.get(0).toFloat()
        // Your touch model (where you really land on each key, learned from taps): the swipe
        // path is shifted back by that drift before the engine reads it
        val touchKeys = try {
            if (org.futo.inputmethod.latin.tap.TapPredictor.enabled) org.futo.inputmethod.latin.tap.TapKeyResolver.lettersOf(kb) else emptyList()
        } catch (e: Exception) { emptyList() }
        val drifts = if (touchKeys.size < 20) emptyList() else {
            val tm = org.futo.inputmethod.latin.tap.TapPredictor.touchModel(context)
            org.futo.inputmethod.latin.tap.SwipeAdjust.drifts(touchKeys) { tm.forKey(it) }
        }
        val corrected = { seg: InputPointers.GestureSegment ->
            if (drifts.isEmpty()) seg.x.primitiveArray to seg.y.primitiveArray
            else org.futo.inputmethod.latin.tap.SwipeAdjust.correct(seg.x.primitiveArray, seg.y.primitiveArray, seg.x.length, touchKeys, drifts)
        }
        val transformSegment = { seg: InputPointers.GestureSegment -> val (cx, cy) = corrected(seg); SwipeDecoder.SwipeSeg(
            x = cx.take(seg.x.length).map {
                it.toFloat() / keyboardWidth * appliedLayoutInfo.sx + appliedLayoutInfo.ox
            }.toFloatArray(),
            y = cy.take(seg.y.length).map {
                minOf(1.0f, (it.toFloat() / keyboardHeight) * (4.0f / 3.0f) * appliedLayoutInfo.sy + appliedLayoutInfo.oy )
            }.toFloatArray(),
            t = seg.t.primitiveArray.take(seg.t.length).map { it - earliestTime }.toFloatArray()
        ) }

        val left = mutableListOf<SwipeDecoder.SwipeSeg>()
        val right = mutableListOf<SwipeDecoder.SwipeSeg>()

        if(count == 1) {
            left.add(transformSegment(segments.first()))
        } else {
            left.addAll(segments.filter { it.pointerId == 0 }.map { transformSegment(it) })
            right.addAll(segments.filter { it.pointerId == 1 }.map { transformSegment(it) })
        }

        val wordsContext = ngramContext?.fullContext
            ?.lineSequence()
            ?.lastOrNull()
            ?.splitToSequence(whitespaceRegex)
            ?.filter { it.isNotEmpty() }
            ?.toList()
            ?.takeLast(10)
            ?: emptyList()

        // Custom build: if the swipe model can't be loaded (e.g. a missing or corrupt model
        // file), fall back to the older swipe engine instead of crashing the keyboard.
        if(decoderFailed) return null
        val decoder = try {
            getOrInitDecoder()
        } catch(e: Exception) {
            Log.e("SwipeDecoderDictionary", "Could not load swipe model, using the older swipe engine", e)
            decoderFailed = true
            return null
        }
        decoder.setContext(wordsContext)
        appliedTrieWeights = trieWeights

        val isMultiSwipe = (left.size + right.size) > 1
        val beamWidth = when {
            isMultiSwipe && !useHighBeam -> BeamValues.midBeam
            !useHighBeam -> BeamValues.shortBeam
            else -> BeamValues.highBeam
        }

        // 8 candidates when the swipe ends: the typing model and your own words re-score them and
        // the best 4 are shown (a word the engine ranked 5th-8th, like "clicking", can still win)
        val topK = if(useHighBeam) 8 else 1

        val results = synchronized(BinaryDictionary.sTrieUsageLock) {
            if(appliedTries?.isEmpty() != false) {
                Log.e("SwipeDecoderDictionary", "Applied tries are blank! $appliedTries")
                return null
            }
            decoder.recognize(
                 left.toTypedArray(), right.toTypedArray(),
                 topK = topK,
                 beamWidth = beamWidth,
                 trieWeights = trieWeights
            )
        }

        // basically update it at end of swiping
        if(useHighBeam) appliedScoring.value = decoder.scoring

        if(useHighBeam && count == 1) {
            try {
                captureForRecording(kb, segments.first(), results.map { it.word }, wordsContext)
            } catch(e: Exception) {
                Log.w("SwipeDecoderDictionary", "Could not capture swipe for recording", e)
            }
        }

        if(useHighBeam) {
            try {
                val t = decoder.lastTiming()
                SwipeDiagnostics.lastSwipe.value = SwipeDiagnostics.LastSwipe(
                    timeMillis = System.currentTimeMillis(),
                    encoder = if(usingCustomModel)
                        "Custom: " + (org.futo.inputmethod.latin.swipe.CustomSwipeModel.info(context)?.displayName ?: "custom")
                    else "FUTO " + SWIPE_MODEL.substringBeforeLast('/').substringAfterLast('/'),
                    refinerActive = decoder.hasDecoder(),
                    contextModelActive = decoder.hasLm(),
                    totalMs = t.totalUs / 1000f,
                    encoderMs = t.encoderUs / 1000f,
                    refinerMs = t.decoderUs / 1000f,
                    searchMs = t.beamUs / 1000f,
                    contextMs = t.lmUs / 1000f,
                    beamWidth = beamWidth,
                    candidates = results.map { it.word },
                )
            } catch(e: Exception) {
                Log.w("SwipeDecoderDictionary", "Could not record swipe diagnostics", e)
            }
        }

        if(BuildConfig.DEBUG || System.currentTimeMillis() < debugLogUntil) {
            Log.d("SwipeDecoderDictionary", "Beam width: ${beamWidth} (multiswipe=$isMultiSwipe useHighBeam=$useHighBeam)")
            Log.d("SwipeDecoderDictionary", "Timing: ${decoder.lastTiming()}")
            Log.d("SwipeDecoderDictionary", "Left = $left")
            Log.d("SwipeDecoderDictionary", "Right = $right")

            if(left.size == 1) {
                val lf = left.first()
                var lastT = 0
                val ls = (lf.x.zip(lf.y)).zip(lf.t.toList()).map { v ->
                    val x = (v.first.first * 100).roundToInt() / 100.0f
                    val y = (v.first.second * 1000).roundToInt() / 1000.0f
                    val t = v.second.toInt()

                    SwipePoiSer(x, y, t)
                }.filter {
                    if(it.t == 0 || (it.t - lastT) > 33) {
                        lastT = it.t
                        true
                    } else {
                        false
                    }
                }

                val ser = Json.encodeToString(SwipeSegSer.serializer(), SwipeSegSer(ls))
                Log.d("SwipeDecoderDictionary", "json = $ser")
            }

            Log.d("SwipeDecoderDictionary", "Context = $wordsContext")
            Log.d("SwipeDecoderDictionary", "curr scale is  ${appliedLayoutInfo.sx} ${appliedLayoutInfo.sy}")
            Log.d("SwipeDecoderDictionary", "curr offset is ${appliedLayoutInfo.ox} ${appliedLayoutInfo.oy}")
            Log.d("SwipeDecoderDictionary", "outputs = ${results.joinToString { "Word(\"${it.word}\", score=${it.score}, lm=${it.lmScore}, ctc=${it.ctcScore})" }}")
        }

        // The keyboard's main typing model re-scores the engine's top candidates. At a sentence
        // start the engine's own context model didn't run (no words before, and it can't see
        // punctuation), so "if"/"oh" lost to the far more common "of"; mid-sentence it adds a
        // lighter second opinion. See SwipeAdjust for the measured weights.
        val textBefore = ngramContext?.fullContext?.substringAfterLast('\n') ?: ""
        var scores = FloatArray(results.size) { results[it].score }
        if (useHighBeam && results.size >= 2) {
            val start = org.futo.inputmethod.latin.tap.SwipeAdjust.isSentenceStart(textBefore)
            val scorer = sentenceScorer
            var note = "not re-scored (typing model not available)"
            if (scorer != null) try {
                val prefix = textBefore.trimEnd()
                val forms = results.map {
                    if (start) org.futo.inputmethod.latin.tap.SwipeAdjust.sentenceForm(it.word)
                    else org.futo.inputmethod.latin.tap.SwipeAdjust.midForm(it.word)
                }
                val weight = if (start) org.futo.inputmethod.latin.tap.SwipeAdjust.SENTENCE_START_WEIGHT
                    else org.futo.inputmethod.latin.tap.SwipeAdjust.MID_SENTENCE_WEIGHT
                val t0 = System.nanoTime()
                val lm = kotlinx.coroutines.runBlocking {
                    kotlinx.coroutines.withTimeoutOrNull(SENTENCE_SCORE_TIMEOUT_MS) { scorer(prefix, forms) }
                }
                val ms = (System.nanoTime() - t0) / 1_000_000
                val where = if (start) "sentence start" else "mid-sentence"
                if (lm != null) {
                    val before = results[scores.indices.maxByOrNull { scores[it] } ?: 0].word
                    scores = org.futo.inputmethod.latin.tap.SwipeAdjust.rerank(scores, lm, weight)
                    val after = results[scores.indices.maxByOrNull { scores[it] } ?: 0].word
                    note = "$where: " + (if (before != after) "re-scored by the typing model: $before -> $after" else "re-scored by the typing model, kept $before") + " ($ms ms)"
                } else note = "$where: not re-scored (typing model not loaded or busy, $ms ms)"
            } catch (e: Exception) {
                Log.w("SwipeDecoderDictionary", "Swipe re-scoring failed", e)
                note = "re-scoring failed"
            }
            SwipeDiagnostics.lastSwipe.value?.let { SwipeDiagnostics.lastSwipe.value = it.copy(sentenceStart = note) }
        }

        // Words you've typed before count a little more ("clicking" after typing it twice)
        if (useHighBeam) try {
            val memory = org.futo.inputmethod.latin.xlm.personal.PersonalisationStore.memory
            scores = org.futo.inputmethod.latin.tap.SwipeAdjust.withPersonalBoost(scores, results.map { memory.count(it.word) })
        } catch (e: Exception) { Log.w("SwipeDecoderDictionary", "Personal boost failed", e) }
        val shown = scores.indices.sortedByDescending { scores[it] }.take(4).toSet()

        val list = ArrayList<SuggestedWords.SuggestedWordInfo>(results.size)
        results.forEachIndexed { i, it ->
            if (useHighBeam && i !in shown) return@forEachIndexed
            list.add(SuggestedWords.SuggestedWordInfo(
                it.word, "", (scores[i] * 1000.0f + 10000.0f).toInt(), SuggestedWords.SuggestedWordInfo.KIND_CORRECTION, this, 0, 0
            ).apply {
                mOriginatesFromSwipeModel = true
            })
        }

        return list
    }

    /** Stage 1 of the swipe plan: hand the finished swipe to the (opt-in) recorder. */
    private fun captureForRecording(
        kb: Keyboard,
        seg: InputPointers.GestureSegment,
        candidates: List<String>,
        wordsContext: List<String>,
    ) {
        // Also when only tap recording is on: it logs each swipe's outcome
        if(!context.getSetting(SwipeRecordingEnabled) && !context.getSetting(org.futo.inputmethod.latin.tap.TapRecordingEnabled)) return
        val attrs = Settings.getInstance().current?.mInputAttributes ?: return
        // Never record in password / incognito / no-learning fields
        if(attrs.mNoLearning || attrs.mIsPasswordField) return

        val w = kb.mBaseWidth.toFloat()
        val h = (kb.mBaseHeight - kb.mPadding.bottom).toFloat()
        if(w <= 0f || h <= 0f) return
        val n = seg.x.length
        val t0 = seg.t.get(0).toFloat()
        val path = SwipePath(
            x = (0 until n).map { round4(seg.x.get(it) / w) },
            y = (0 until n).map { round4(seg.y.get(it) / h) },
            t = (0 until n).map { seg.t.get(it) - t0 },
        )
        val letterKeys = kb.sortedKeys
            .filter { Character.isLetter(it.swipeCode) }
            .distinctBy { Character.toLowerCase(it.swipeCode) }
            .sortedBy { Character.toLowerCase(it.swipeCode) }
        val keys = SwipeKeys(
            letters = letterKeys.joinToString("") { Character.toString(Character.toLowerCase(it.swipeCode)) },
            x = letterKeys.map { round4((it.drawX + it.drawWidth / 2.0f) / w) },
            y = letterKeys.map { round4((it.y + it.verticalGap / 2.0f + it.height / 2.0f) / h) },
        )
        val layout = appliedLayoutInfo
        val frame = SwipeModelFrame(
            letters = layout.letters, xs = layout.xs, ys = layout.ys,
            sx = layout.sx, sy = layout.sy, ox = layout.ox, oy = layout.oy,
            refiner = decoder?.hasDecoder() == true, contextModel = decoder?.hasLm() == true,
        )
        SwipeRecording.onSwipe(context, SwipeCapture(
            timeMillis = System.currentTimeMillis(),
            path = path, keys = keys, frame = frame,
            candidates = candidates, context = wordsContext,
        ))
    }

    private fun round4(v: Float) = (v * 10000f).roundToInt() / 10000f

    data class PendingLayoutInfo(val layout: LayoutInfoForModel, val tries: List<Long>)
    private var pendingLayoutInfo: PendingLayoutInfo? = null
    private fun applyPendingLayoutInfo() {
        decoder?.let { d ->
            pendingLayoutInfo?.let { pend ->
                //Log.d("SwipeDecoderDictionary", "Applying layout info: $pend")
                d.setMode(
                    letters=pend.layout.letters,
                    cx=pend.layout.xs.toFloatArray(),
                    cy=pend.layout.ys.toFloatArray(),
                    tries=pend.tries.toLongArray(),
                    // FUTO's layout refiner only works with FUTO's encoder
                    decoderPath=if(usingCustomModel) "" else getFilePath(context, pend.layout.decoder),
                    lmModelPath=getFilePath(context, pend.layout.lm),
                    lmVocabPath=getFilePath(context, vocabFor(pend.layout.lm))
                )
                appliedScoring.value = d.scoring
                appliedLayoutInfo = pend.layout
                appliedTries = pend.tries.toLongArray()
                lastLayoutInfo = pend
            }
            pendingLayoutInfo = null
        }
    }

    fun updateKeyboard(pendingLayoutInfo: PendingLayoutInfo) {
        this.pendingLayoutInfo = pendingLayoutInfo
        applyPendingLayoutInfo()
    }

    override fun isInDictionary(word: String?): Boolean {
        return false
    }

    fun invalidateTries() {
        if(appliedTries?.isEmpty() != false) return
        decoder?.setMode(tries = emptyList<Long>().toLongArray())
        appliedTries = null
    }
}