package org.futo.inputmethod.latin.spellcheck

import org.futo.inputmethod.latin.BinaryDictionary
import org.futo.inputmethod.latin.Dictionary
import org.futo.inputmethod.latin.NgramContext
import org.futo.inputmethod.latin.common.ComposedData
import org.futo.inputmethod.latin.common.InputPointers
import org.futo.inputmethod.latin.common.CoordinateUtils
import org.futo.inputmethod.latin.common.StringUtils
import org.futo.inputmethod.latin.settings.SettingsValuesForSuggestion
import org.futo.inputmethod.latin.utils.SuggestionResults
import org.futo.inputmethod.latin.SuggestedWords
import org.futo.inputmethod.latin.xlm.grammar.RomanUrdu
import org.futo.inputmethod.latin.xlm.personal.EverydayEnglish
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.Locale
import kotlin.random.Random

/**
 * Runs the spell checker's real word-checking path (dictionary lookup, the native suggestion
 * engine with a QWERTY proximity grid, and the session's result logic) against the bundled
 * English dictionary on this machine, and measures accuracy.
 *
 * Needs a desktop build of libjni_latinime.so on java.library.path (VOICE_HOST_LIB_DIR, see
 * native/jni/tests_host); skipped otherwise.
 */
class SpellCheckerHostTest {
    private fun libAvailable() = (System.getProperty("java.library.path") ?: "").split(':')
        .any { File(it, "libjni_latinime.so").isFile }

    private val dictFile = listOf("java/res-large/raw/main_en.dict", "../java/res-large/raw/main_en.dict")
        .map { File(it) }.firstOrNull { it.isFile }

    // ---- QWERTY layout like the spell checker's 480x301 keyboard ----
    private class K(val c: Char, val x: Int, val y: Int, val w: Int, val h: Int)
    private val W = 480; private val H = 240; private val KW = 48; private val KH = 60
    private val keys: List<K> = run {
        val rows = listOf("qwertyuiop", "asdfghjkl", "zxcvbnm")
        val offs = listOf(0, KW / 2, KW * 3 / 2)
        rows.flatMapIndexed { r, row -> row.mapIndexed { i, c -> K(c, offs[r] + i * KW, r * KH, KW, KH) } }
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

    private fun coordinates(cps: IntArray): IntArray {
        val out = CoordinateUtils.newCoordinateArray(cps.size)
        cps.forEachIndexed { i, cp ->
            val k = keys.firstOrNull { it.c.code == Character.toLowerCase(cp) }
            if (k != null) CoordinateUtils.setXYInArray(out, i, k.x + k.w / 2, k.y + k.h / 2)
            else CoordinateUtils.setXYInArray(out, i, -1, -1)
        }
        return out
    }

    private class Checker(val dict: BinaryDictionary, val prox: Long, val coords: (IntArray) -> IntArray) {
        val settings = SettingsValuesForSuggestion(true, false)
        fun valid(text: String): Boolean {
            if (dict.isValidWord(text)) return true
            val cap = StringUtils.getCapitalizationType(text)
            if (cap == StringUtils.CAPITALIZE_NONE) return false
            val lower = text.lowercase()
            if (dict.isValidWord(lower)) return true
            if (cap == StringUtils.CAPITALIZE_FIRST) return false
            return dict.isValidWord(StringUtils.capitalizeFirstAndDowncaseRest(lower, Locale.ENGLISH))
        }
        /** Same steps as AndroidWordLevelSpellCheckerSession for a word not in the dictionary. */
        fun suggest(text: String, limit: Int = 5): AndroidWordLevelSpellCheckerSession.Result {
            // What WordComposer.setComposingWord produces: each letter at its key's centre
            val cps = StringUtils.toCodePointArray(text)
            val xy = coords(cps)
            val pointers = InputPointers(cps.size)
            for (i in cps.indices) pointers.addPointer(CoordinateUtils.xFromArray(xy, i), CoordinateUtils.yFromArray(xy, i), 0, 0)
            val composed = ComposedData(pointers, false, text)
            val results = SuggestionResults(SuggestedWords.MAX_SUGGESTIONS, false, false)
            dict.getSuggestions(composed, NgramContext.EMPTY_PREV_WORDS_INFO, prox,
                settings, 0, 1.0f, floatArrayOf(Dictionary.NOT_A_WEIGHT_OF_LANG_MODEL_VS_SPATIAL_MODEL))
                ?.let { results.addAll(it) }
            return AndroidWordLevelSpellCheckerSession.getResult(StringUtils.getCapitalizationType(text),
                Locale.ENGLISH, limit, 0.11f, text, results)
        }
    }

    private fun checker(): Checker? {
        if (!libAvailable() || dictFile == null) return null
        val d = BinaryDictionary(dictFile.absolutePath, 0, dictFile.length(), false, Locale.ENGLISH, Dictionary.TYPE_MAIN, false)
        if (!d.isValidDictionary) return null
        return Checker(d, proximityHandle(), ::coordinates)
    }

    // ---- test data ----
    private val everydayText = """
        Hey are you free later today? I was thinking we could grab lunch near the office.
        Thanks for sending the photos, they look great. I'll call you tomorrow morning after my meeting.
        Can you pick up some milk and bread on your way home? The kids want pancakes for breakfast.
        I'm running a bit late because of traffic, should be there in twenty minutes.
        Did you finish the report for Monday? Let me know if you need help with the numbers.
        My phone battery died last night so I missed your messages, sorry about that.
        We should plan a trip somewhere quiet this summer, maybe the mountains or the beach.
        The weather has been really strange this week, hot one day and cold the next.
        Please remember to bring your charger and the documents for the appointment.
        Happy birthday! Hope you have an amazing day with your family and friends.
        I don't think I can make it tonight, something came up at work.
        What time does the movie start? We could have dinner before if there's time.
        I've been reading a really interesting book about history and science lately.
        Could you send me the address again? I can't find the message anywhere.
        Let's meet at the station at six and walk to the restaurant together.
        She said the package should arrive on Wednesday, but it might be delayed.
        Honestly I'm exhausted, it's been a long week and I just want to sleep.
        Congratulations on the new job, that's fantastic news and you really deserve it.
        The internet keeps disconnecting, I'll restart the router and try again.
        Don't forget we have the doctor's appointment on Thursday afternoon.
    """.trimIndent()

    /** Common real-world misspellings → intended word */
    private val misspellings = listOf(
        "recieve" to "receive", "definately" to "definitely", "seperate" to "separate", "occured" to "occurred",
        "untill" to "until", "wich" to "which", "beleive" to "believe", "tommorow" to "tomorrow",
        "acheive" to "achieve", "goverment" to "government", "enviroment" to "environment",
        "neccessary" to "necessary", "accomodate" to "accommodate", "truely" to "truly", "wierd" to "weird",
        "freind" to "friend", "becuase" to "because", "thier" to "their", "teh" to "the", "adn" to "and",
        "taht" to "that", "waht" to "what", "jsut" to "just", "knwo" to "know", "realy" to "really",
        "begining" to "beginning", "beautifull" to "beautiful", "calender" to "calendar", "embarass" to "embarrass",
        "existance" to "existence", "foriegn" to "foreign", "grammer" to "grammar", "happend" to "happened",
        "immediatly" to "immediately", "independant" to "independent", "knowlege" to "knowledge",
        "liason" to "liaison", "maintenence" to "maintenance", "noticable" to "noticeable", "ocassion" to "occasion",
        "persistant" to "persistent", "posession" to "possession", "prefered" to "preferred",
        "publically" to "publicly", "reccomend" to "recommend", "refered" to "referred", "relevent" to "relevant",
        "rember" to "remember", "resturant" to "restaurant", "sucess" to "success", "suprise" to "surprise",
        "tounge" to "tongue", "wether" to "whether", "writting" to "writing", "alright" to "alright",
        "arguement" to "argument", "basicly" to "basically", "buisness" to "business", "comming" to "coming",
        "commitee" to "committee", "completly" to "completely", "concious" to "conscious", "curiousity" to "curiosity",
        "dissapoint" to "disappoint", "familar" to "familiar", "finaly" to "finally", "fourty" to "forty",
        "gaurd" to "guard", "harrass" to "harass", "intresting" to "interesting", "libary" to "library",
        "lisence" to "license", "mispell" to "misspell", "neice" to "niece", "occurence" to "occurrence",
        "peice" to "piece", "probaly" to "probably", "pronounciation" to "pronunciation", "recieved" to "received",
        "sentance" to "sentence", "similiar" to "similar", "speach" to "speech", "stoped" to "stopped",
        "strenght" to "strength", "tomatos" to "tomatoes", "tommorrow" to "tomorrow", "togehter" to "together",
        "wierdest" to "weirdest", "yatch" to "yacht", "youre" to "you're", "dont" to "don't", "cant" to "can't",
        "im" to "I'm", "didnt" to "didn't", "wont" to "won't", "thats" to "that's", "isnt" to "isn't",
    )

    private val neighbours: Map<Char, String> = mapOf(
        'q' to "wa", 'w' to "qeas", 'e' to "wrsd", 'r' to "etdf", 't' to "ryfg", 'y' to "tugh", 'u' to "yihj",
        'i' to "uojk", 'o' to "ipkl", 'p' to "ol", 'a' to "qwsz", 's' to "awedxz", 'd' to "serfcx", 'f' to "drtgvc",
        'g' to "ftyhbv", 'h' to "gyujnb", 'j' to "huikmn", 'k' to "jiolm", 'l' to "kop", 'z' to "asx",
        'x' to "zsdc", 'c' to "xdfv", 'v' to "cfgb", 'b' to "vghn", 'n' to "bhjm", 'm' to "njk")

    /** Keyboard slips on real words: a neighbouring key, two letters swapped, a letter missed or doubled. */
    private fun keyboardTypos(words: List<String>, isValid: (String) -> Boolean): List<Pair<String, String>> {
        val r = Random(42)
        val out = ArrayList<Pair<String, String>>()
        for (w in words) {
            if (w.length < 4 || !w.all { it in 'a'..'z' }) continue
            val i = r.nextInt(1, w.length) // keep the first letter, like most real slips
            val typo = when (r.nextInt(4)) {
                0 -> w.substring(0, i) + neighbours.getValue(w[i]).random(r) + w.substring(i + 1)
                1 -> if (i < w.length - 1) w.substring(0, i) + w[i + 1] + w[i] + w.substring(i + 2) else w.dropLast(1)
                2 -> w.removeRange(i, i + 1)
                else -> w.substring(0, i) + w[i] + w.substring(i)
            }
            if (typo != w && !isValid(typo)) out.add(typo to w)
        }
        return out
    }

    private fun words(text: String) = Regex("[A-Za-z']+").findAll(text).map { it.value.trim('\'') }
        .filter { it.isNotEmpty() }.toList()

    @Test
    fun accuracyOnRealDictionary() {
        val c = checker()
        assumeTrue("desktop libjni_latinime.so or dictionary not available", c != null)
        c!!
        val report = StringBuilder()

        // 1. Correct everyday words must not be underlined
        val correct = (words(everydayText) + EverydayEnglish.REPLAY.flatMap { words(it) }).distinct()
        val falseFlags = correct.filter { !c.valid(it) }
        report.append("Correct words: ${correct.size}, wrongly underlined: ${falseFlags.size} " +
                "(${"%.1f".format(100f * falseFlags.size / correct.size)}%) ${falseFlags.take(20)}\n")

        // 2. Misspellings: underlined, and the intended word suggested
        fun evaluate(name: String, pairs: List<Pair<String, String>>) {
            var detected = 0; var top1 = 0; var top3 = 0; var top5 = 0; var recommended = 0
            val misses = ArrayList<String>()
            for ((typo, meant) in pairs) {
                if (c.valid(typo)) { misses.add("$typo(valid)"); continue }
                detected++
                val res = c.suggest(typo)
                val s = res.mSuggestions?.toList() ?: emptyList()
                val idx = s.indexOfFirst { it.equals(meant, ignoreCase = true) }
                if (idx == 0) top1++
                if (idx in 0..2) top3++
                if (idx in 0..4) top5++ else misses.add("$typo→${s.take(3)}")
                if (res.mHasRecommendedSuggestions) recommended++
            }
            val n = pairs.size.toFloat()
            report.append("$name: ${pairs.size} | underlined ${"%.1f".format(100 * detected / n)}% | " +
                    "right word 1st ${"%.1f".format(100 * top1 / n)}%, in top 3 ${"%.1f".format(100 * top3 / n)}%, " +
                    "in top 5 ${"%.1f".format(100 * top5 / n)}% | confident ${"%.1f".format(100 * recommended / n)}%\n" +
                    "   misses: ${misses.take(25)}\n")
        }
        evaluate("Common misspellings", misspellings.filter { it.first != it.second })
        val typos = keyboardTypos(correct.map { it.lowercase() }.distinct()) { c.valid(it) }
        evaluate("Keyboard slips", typos)

        // 3. Roman Urdu words: the dictionary alone underlines them; the custom checker doesn't
        val urdu = listOf("nahi", "acha", "yaar", "kya", "hai", "mujhe", "kal", "abhi", "bohat", "theek", "haan", "kyun", "shukriya", "bhai")
        val dictFlags = urdu.count { !c.valid(it) }
        val ours = urdu.count { !c.valid(it) && !RomanUrdu.isRomanUrduWord(it) }
        report.append("Roman Urdu words underlined: dictionary alone $dictFlags of ${urdu.size}, with your words counted $ours\n")

        println("==== Spell checker accuracy ====\n$report")
        File(System.getProperty("java.io.tmpdir"), "spellcheck-report.txt").writeText(report.toString())

        assertTrue("too many correct words underlined: $falseFlags", falseFlags.size <= correct.size / 50)
        assertEquals(0, ours)
    }

    @Test
    fun personalWordsCountAsCorrect() {
        val counts = mapOf("Zainab" to 5, "gonna" to 3, "teh" to 1)
        val urdu = setOf("nahi", "kal")
        fun known(w: String) = SpellCheckerPersonalWords.isKnownIn(w, { it in urdu }, { counts[it] ?: 0 }, { 0 })
        assertTrue(known("Zainab"))
        assertTrue(known("gonna"))
        assertTrue(known("nahi"))
        assertTrue(known("Nahi"))
        assertFalse(known("teh")) // kept only once: still a typo
        assertFalse(known("qwzx"))
    }
}
