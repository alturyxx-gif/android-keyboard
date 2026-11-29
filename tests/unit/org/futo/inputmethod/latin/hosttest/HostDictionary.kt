package org.futo.inputmethod.latin.hosttest

import org.futo.inputmethod.latin.BinaryDictionary
import org.futo.inputmethod.latin.Dictionary
import org.futo.inputmethod.latin.NgramContext
import org.futo.inputmethod.latin.common.ComposedData
import org.futo.inputmethod.latin.common.CoordinateUtils
import org.futo.inputmethod.latin.common.InputPointers
import org.futo.inputmethod.latin.common.StringUtils
import org.futo.inputmethod.latin.settings.SettingsValuesForSuggestion
import org.futo.inputmethod.latin.utils.BinaryDictionaryUtils
import java.io.File
import java.util.Locale

/**
 * The keyboard's real dictionary engine on this machine: the bundled English dictionary, a
 * QWERTY proximity grid, and the native suggestion code. Needs a desktop build of
 * libjni_latinime.so on java.library.path (see native/jni/tests_host); [open] returns null
 * otherwise.
 */
class HostDictionary private constructor(val dict: BinaryDictionary, private val prox: Long) {
    class Key(val c: Char, val x: Int, val y: Int, val w: Int, val h: Int) {
        val cx get() = x + w / 2
        val cy get() = y + h / 2
    }

    companion object {
        const val W = 480; const val H = 240; const val KW = 48; const val KH = 60
        val keys: List<Key> = run {
            val rows = listOf("qwertyuiop", "asdfghjkl", "zxcvbnm")
            val offs = listOf(0, KW / 2, KW * 3 / 2)
            rows.flatMapIndexed { r, row -> row.mapIndexed { i, c -> Key(c, offs[r] + i * KW, r * KH, KW, KH) } }
        }
        val neighbours: Map<Char, String> = mapOf(
            'q' to "wa", 'w' to "qeas", 'e' to "wrsd", 'r' to "etdf", 't' to "ryfg", 'y' to "tugh", 'u' to "yihj",
            'i' to "uojk", 'o' to "ipkl", 'p' to "ol", 'a' to "qwsz", 's' to "awedxz", 'd' to "serfcx", 'f' to "drtgvc",
            'g' to "ftyhbv", 'h' to "gyujnb", 'j' to "huikmn", 'k' to "jiolm", 'l' to "kop", 'z' to "asx",
            'x' to "zsdc", 'c' to "xdfv", 'v' to "cfgb", 'b' to "vghn", 'n' to "bhjm", 'm' to "njk")

        private fun libAvailable() = (System.getProperty("java.library.path") ?: "").split(':')
            .any { File(it, "libjni_latinime.so").isFile }

        fun open(): HostDictionary? {
            val f = listOf("java/res-large/raw/main_en.dict", "../java/res-large/raw/main_en.dict")
                .map { File(it) }.firstOrNull { it.isFile } ?: return null
            if (!libAvailable()) return null
            val d = BinaryDictionary(f.absolutePath, 0, f.length(), false, Locale.ENGLISH, Dictionary.TYPE_MAIN, false)
            if (!d.isValidDictionary) return null
            return HostDictionary(d, proximityHandle())
        }

        private fun proximityHandle(): Long {
            val gw = 32; val gh = 16; val maxProx = 16
            val cellW = (W + gw - 1) / gw; val cellH = (H + gh - 1) / gh
            val threshold = (KW * 1.2f).toInt(); val t2 = threshold * threshold
            val prox = IntArray(gw * gh * maxProx) { -1 }
            for (gy in 0 until gh) for (gx in 0 until gw) {
                val cx = gx * cellW + cellW / 2; val cy = gy * cellH + cellH / 2
                var n = 0
                for (k in keys) {
                    val dx = maxOf(k.x - cx, 0, cx - (k.x + k.w - 1)); val dy = maxOf(k.y - cy, 0, cy - (k.y + k.h - 1))
                    if (dx * dx + dy * dy < t2 && n < maxProx) prox[(gy * gw + gx) * maxProx + n++] = k.c.code
                }
            }
            val m = Class.forName("org.futo.inputmethod.keyboard.ProximityInfo").getDeclaredMethod(
                "setProximityInfoNative", Int::class.java, Int::class.java, Int::class.java, Int::class.java,
                Int::class.java, Int::class.java, IntArray::class.java, Int::class.java, IntArray::class.java,
                IntArray::class.java, IntArray::class.java, IntArray::class.java, IntArray::class.java,
                FloatArray::class.java, FloatArray::class.java, FloatArray::class.java)
            m.isAccessible = true
            return m.invoke(null, W, H, gw, gh, KW, KH, prox, keys.size,
                keys.map { it.x }.toIntArray(), keys.map { it.y }.toIntArray(), keys.map { it.w }.toIntArray(),
                keys.map { it.h }.toIntArray(), keys.map { it.c.code }.toIntArray(), null, null, null) as Long
        }
    }

    private val settings = SettingsValuesForSuggestion(true, false)

    /** Taps at the centre of each typed letter's key */
    fun centres(text: String): IntArray {
        val cps = StringUtils.toCodePointArray(text)
        val out = CoordinateUtils.newCoordinateArray(cps.size)
        cps.forEachIndexed { i, cp ->
            val k = keys.firstOrNull { it.c.code == Character.toLowerCase(cp) }
            if (k != null) CoordinateUtils.setXYInArray(out, i, k.cx, k.cy) else CoordinateUtils.setXYInArray(out, i, -1, -1)
        }
        return out
    }

    fun isValid(word: String) = dict.isValidWord(word)

    /** The engine's spelling suggestions for [text] typed at [xy] (default: key centres), best first. */
    fun suggest(text: String, previousWord: String? = null, xy: IntArray = centres(text)): List<Pair<String, Int>> {
        val n = StringUtils.toCodePointArray(text).size
        val pointers = InputPointers(n)
        for (i in 0 until n) pointers.addPointer(CoordinateUtils.xFromArray(xy, i), CoordinateUtils.yFromArray(xy, i), 0, 0)
        val ctx = if (previousWord == null) NgramContext.EMPTY_PREV_WORDS_INFO else NgramContext(NgramContext.WordInfo(previousWord))
        val out = dict.getSuggestions(ComposedData(pointers, false, text), ctx, prox, settings, 0, 1.0f,
            floatArrayOf(Dictionary.NOT_A_WEIGHT_OF_LANG_MODEL_VS_SPATIAL_MODEL)) ?: return emptyList()
        return out.sortedByDescending { it.mScore }.map { it.mWord to it.mScore }
    }

    fun normalized(typed: String, candidate: String, score: Int) = BinaryDictionaryUtils.calcNormalizedScore(typed, candidate, score)
}
