package org.futo.inputmethod.latin.tap

import org.futo.inputmethod.latin.hosttest.HostDictionary
import org.futo.inputmethod.latin.xlm.personal.EverydayEnglish
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import kotlin.random.Random

/**
 * Measures the two-word correction on the real dictionary engine (desktop build), with
 * mistakes like "helobthre" for "hello there": two words joined by a letter above the space
 * bar, with slips in both. Also checks that misspelled single words are not split.
 */
class FuzzySplitHostTest {
    private val letters = setOf('c', 'v', 'b', 'n')

    private val text = (EverydayEnglish.REPLAY + listOf(
        "Hey are you free later today I was thinking we could grab lunch near the office",
        "Thanks for sending the photos they look great I will call you tomorrow morning after my meeting",
        "Can you pick up some milk and bread on your way home the kids want pancakes for breakfast",
        "I am running a bit late because of traffic should be there in twenty minutes",
        "Did you finish the report for Monday let me know if you need help with the numbers",
        "My phone battery died last night so I missed your messages sorry about that",
        "We should plan a trip somewhere quiet this summer maybe the mountains or the beach",
        "Please remember to bring your charger and the documents for the appointment",
        "What time does the movie start we could have dinner before if there is time",
        "Could you send me the address again I can not find the message anywhere",
        "Let us meet at the station at six and walk to the restaurant together",
        "Honestly I am exhausted it has been a long week and I just want to sleep",
    )).joinToString(" ")

    private fun words(t: String) = Regex("[A-Za-z]+").findAll(t).map { it.value.lowercase() }.toList()

    private fun slip(w: String, r: Random): String {
        if (w.length < 3) return w
        val i = r.nextInt(1, w.length)
        val nb = HostDictionary.neighbours
        return when (r.nextInt(4)) {
            0 -> w.substring(0, i) + (nb[w[i]] ?: "e").random(r) + w.substring(i + 1)
            1 -> if (i < w.length - 1) w.substring(0, i) + w[i + 1] + w[i] + w.substring(i + 2) else w.dropLast(1)
            2 -> w.removeRange(i, i + 1)
            else -> w.substring(0, i) + w[i] + w.substring(i)
        }
    }
    private fun slips(w: String, n: Int, r: Random): String { var s = w; repeat(n) { s = slip(s, r) }; return s }

    private class Case(val typed: String, val meant: String, val prev: String?)

    private fun pairCases(host: HostDictionary): List<Case> {
        val r = Random(7)
        val ws = words(text)
        val out = ArrayList<Case>()
        for (i in 0 until ws.size - 1) {
            val a = ws[i]; val b = ws[i + 1]
            if (a.length < 2 || b.length < 2 || a.length + b.length < 5) continue
            if (r.nextInt(3) != 0) continue
            val sep = "bbbvn".random(r)
            val typed = slips(a, listOf(0, 1, 1, 2).random(r), r) + sep + slips(b, listOf(0, 1, 1, 2).random(r), r)
            if (host.isValid(typed)) continue
            out.add(Case(typed, "$a $b", ws.getOrNull(i - 1)))
        }
        return out
    }

    /** Two words with the space left out, with 0-1 slips ("iwill", "alsoimma") */
    private fun missingSpaceCases(host: HostDictionary): List<Case> {
        val r = Random(21)
        val ws = words(text)
        val out = ArrayList<Case>()
        for (i in 0 until ws.size - 1) {
            val a = ws[i]; val b = ws[i + 1]
            if (a.length + b.length < 5 || r.nextInt(3) != 0) continue
            val typed = (if (r.nextBoolean()) slip(a, r) else a) + (if (r.nextBoolean()) slip(b, r) else b)
            if (host.isValid(typed)) continue
            out.add(Case(typed, "$a $b", ws.getOrNull(i - 1)))
        }
        return out
    }

    /** Single long words with slips that contain c/v/b/n: must stay one word */
    private fun decoys(host: HostDictionary): List<Case> {
        val r = Random(11)
        val pool = (words(text) + listOf("government", "beautiful", "probably", "environment", "remember",
            "because", "business", "conversation", "information", "between", "convenient", "absolutely",
            "everybody", "unbelievable", "obviously", "november", "December", "vacation", "abandoned",
            "combination", "advance", "balance", "behaviour", "breakfast", "neighbour", "available"))
            .map { it.lowercase() }.distinct().filter { it.length >= 6 && it.substring(1, it.length - 2).any { c -> c in letters } }
        return pool.map { w -> Case(slips(w, listOf(1, 1, 2).random(r), r), w, null) }.filter { !host.isValid(it.typed) }
    }

    private fun engine(host: HostDictionary, typed: String) = object : FuzzySplit.Engine {
        override fun suggest(start: Int, end: Int, previousWord: String?) = host.suggest(typed.substring(start, end), previousWord).map { it.first }
        override fun isWord(word: String) = host.isValid(word)
        override fun frequency(word: String) = host.dict.getFrequency(word)
        override fun couldContinue(): Boolean {
            val xy = host.centres(typed); val n = typed.length
            val ptrs = org.futo.inputmethod.latin.common.InputPointers(n)
            for (i in 0 until n) ptrs.addPointer(org.futo.inputmethod.latin.common.CoordinateUtils.xFromArray(xy, i), org.futo.inputmethod.latin.common.CoordinateUtils.yFromArray(xy, i), 0, 0)
            return host.dict.getNextValidCodePoints(org.futo.inputmethod.latin.common.ComposedData(ptrs, false, typed))?.isNotEmpty() == true
        }
    }

    private fun singleBest(host: HostDictionary, c: Case): String? = host.suggest(c.typed, c.prev).firstOrNull()?.first

    private data class Score(val autoRight: Int, val autoWrong: Int, val offeredRight: Int, val decoySplit: Int, val singleRight: Int, val inTop2: Int)

    private fun evaluate(host: HostDictionary, pairs: List<Case>, decoys: List<Case>, show: StringBuilder? = null): Score {
        var autoRight = 0; var autoWrong = 0; var offered = 0; var decoySplit = 0; var singleRight = 0; var top2 = 0
        val misses = ArrayList<String>()
        for (c in pairs) {
            val single = singleBest(host, c)
            if (single.equals(c.meant, true)) singleRight++
            val res = FuzzySplit.find(c.typed, letters, engine(host, c.typed), c.prev)
            val right = res?.text.equals(c.meant, true)
            if (res != null && right) offered++
            if (res != null && (right || res.alternative.equals(c.meant, true))) top2++
            if (res?.autocorrect == true) { if (right) autoRight++ else autoWrong++ }
            if (!right) misses.add("${c.typed}→${res?.text}(${c.meant})")
        }
        val decoyHits = ArrayList<String>()
        for (c in decoys) {
            val single = singleBest(host, c)
            val res = FuzzySplit.find(c.typed, letters, engine(host, c.typed), null)
            if (res?.autocorrect == true) { decoySplit++; decoyHits.add("${c.typed}→${res.text}(${c.meant}, single: $single)") }
        }
        show?.append("   pair misses: ${misses.take(20)}\n   single words wrongly split: ${decoyHits.take(15)}\n")
        return Score(autoRight, autoWrong, offered, decoySplit, singleRight, top2)
    }

    @Test
    fun accuracy() {
        val host = HostDictionary.open()
        assumeTrue("desktop libjni_latinime.so not available", host != null)
        host!!
        val pairs = pairCases(host)
        val decoys = decoys(host)
        val report = StringBuilder("Two words joined by b/v/n with 0-2 slips each: ${pairs.size} cases; misspelled single words: ${decoys.size}\n")

        // Tuning grid (printed), then the chosen settings
        for (rank in listOf(0.25f)) for (close in listOf(1f)) {
            val scale = 60f; val margin = 0.5f
            FuzzySplit.FREQ_SCALE = scale; FuzzySplit.AUTO_MARGIN = margin; FuzzySplit.CLOSE_CALL = close; FuzzySplit.RANK_COST = rank
            val s = evaluate(host, pairs, decoys)
            report.append("  rank cost $rank, close call $close: autocorrected right ${s.autoRight}, wrong pair ${s.autoWrong}, " +
                    "right shown ${s.inTop2}, single words split ${s.decoySplit}\n")
        }
        FuzzySplit.FREQ_SCALE = 60f; FuzzySplit.AUTO_MARGIN = 0.5f; FuzzySplit.CLOSE_CALL = 1f; FuzzySplit.RANK_COST = 0.25f
        // Missing spaces (no letter in between): with and without the new rule
        val missing = missingSpaceCases(host)
        for ((allow, clean) in listOf(false to true, true to false, true to true)) {
            val mc = 1.5f
            FuzzySplit.ALLOW_MISSING_SPACE = allow; FuzzySplit.MISSING_SPACE_COST = mc; FuzzySplit.PREFER_CLEAN = clean
            val sb = evaluate(host, pairs, decoys)
            val sm = evaluate(host, missing, emptyList())
            report.append("  missing-space rule ${if (allow) "on, cost $mc, prefer unchanged letters $clean" else "off"}: left-out spaces (${missing.size}) right autocorrected ${sm.autoRight}, " +
                    "shown ${sm.inTop2}, wrong ${sm.autoWrong} | b/v/n cases right ${sb.autoRight}, wrong ${sb.autoWrong}, shown ${sb.inTop2} | single words split ${sb.decoySplit}\n")
        }
        FuzzySplit.ALLOW_MISSING_SPACE = true; FuzzySplit.MISSING_SPACE_COST = 1.5f
        val t0 = System.nanoTime()
        val s = evaluate(host, pairs, decoys, report)
        val msPer = (System.nanoTime() - t0) / 1e6 / (pairs.size + decoys.size)
        val n = pairs.size.toFloat()
        report.append("CHOSEN: one-word engine alone gets ${"%.1f".format(100 * s.singleRight / n)}% right | " +
                "with two-word correction: autocorrected right ${"%.1f".format(100 * s.autoRight / n)}%, " +
                "right pair shown (1st or 2nd) ${"%.1f".format(100 * s.inTop2 / n)}%, autocorrected to a wrong pair ${"%.1f".format(100 * s.autoWrong / n)}% | " +
                "single words wrongly split ${s.decoySplit} of ${decoys.size} | ${"%.1f".format(msPer)} ms per word\n")
        // Cost while typing: every partial word of the sentences (what runs on each key press)
        val partial = words(text).filter { it.length >= 6 }.distinct().take(150).flatMap { w -> (5..w.length).map { w.substring(0, it) } }
        val tp = System.nanoTime()
        partial.forEach { FuzzySplit.find(it, letters, engine(host, it), null) }
        report.append("While typing normal words: ${"%.1f".format((System.nanoTime() - tp) / 1e6 / partial.size)} ms per key press (${partial.size} partial words)\n")
        println("==== Two-word correction ====\n$report")
        File(System.getProperty("java.io.tmpdir"), "fuzzysplit-report.txt").writeText(report.toString())
    }

    @Test
    fun examples() {
        val host = HostDictionary.open()
        assumeTrue(host != null)
        host!!
        fun fix(t: String, prev: String? = null) = FuzzySplit.find(t, letters, engine(host, t), prev)
        println("examples: " + listOf("helobthere", "whatbtiem", "helobthre", "thanksbfro", "seeyoubtmorrow", "imbgoingbto", "canbyoubsendbme", "iwillbcallbyoubltr").map { it to fix(it) })
        val wt = fix("whatbtiem")!!
        assertTrue(wt.toString(), wt.text == "what time" || wt.alternative == "what time")
        assertEquals("can you send me", fix("canbyoubsendbme")?.text)
        val iw = fix("iwill")
        assertTrue(iw.toString(), iw != null && (iw.text.equals("i will", true) || iw.alternative.equals("i will", true)))
        val im = fix("imbgoingbto")!!
        assertTrue(im.toString(), im.text == "I'm going to" || im.alternative == "I'm going to")
        assertNull(fix("government"))
    }

    @Test fun aCompoundIsReadAsTwoWordsNotAFixedShortPiece() {
        val host = HostDictionary.open()
        assumeTrue(host != null); host!!
        // Was "space at" ("ar" fixed to "at") on the phone
        val r = FuzzySplit.find("spacebar", letters, engine(host, "spacebar"), null)
        assertEquals("space bar", r?.text)
    }

    @Test fun unchangedLettersBeatAChangedWord() {
        val host = HostDictionary.open()
        assumeTrue(host != null); host!!
        for ((typed, want) in listOf("icecream" to "ice cream", "spacebar" to "space bar")) {
            val r = FuzzySplit.find(typed, letters, engine(host, typed), null)
            println("CLEAN $typed -> $r")
            assertEquals(want, r?.text)
        }
        assertTrue(FuzzySplit.find("icecream", letters, engine(host, "icecream"), null)!!.autocorrect)
    }

    @Test fun differentRealWordOnTheRealDictionary() {
        val host = HostDictionary.open()
        assumeTrue(host != null); host!!
        assertTrue(InputRules.isDifferentRealWord("goodnight", "goodbye") { host.isValid(it) })
        assertEquals("i love", MissedSpaceSplit.bestSplit("inlove", letters) { host.isValid(it) || it == "i" })
        assertEquals("in love", MissedSpaceSplit.inReading("inlove") { host.isValid(it) })
    }

    @Test fun twoCleanWordsBeatATwoLetterFix() {
        val host = HostDictionary.open()
        assumeTrue(host != null); host!!
        val r = FuzzySplit.find("deepdive", letters, engine(host, "deepdive"), null)
        assertEquals("deep dive", r?.text)
        assertTrue(r!!.autocorrect)
    }

    @Test fun halfTypedWordsAreNeverSplitByAutocorrect() {
        val host = HostDictionary.open()
        assumeTrue(host != null); host!!
        val r = FuzzySplit.find("autocorr", letters, engine(host, "autocorr"), null)
        assertTrue("autocorr -> ${r?.text}", r == null || !r.autocorrect)
        // Every everyday word, cut off after 5+ letters
        val bad = ArrayList<String>()
        for (w in words(text).distinct().filter { it.length >= 7 }) for (n in 5 until w.length) {
            val p = w.substring(0, n)
            val e = engine(host, p)
            if (!e.couldContinue()) continue
            val res = FuzzySplit.find(p, letters, e, null)
            if (res != null && res.autocorrect) bad.add("$p -> ${res.text}")
        }
        assertTrue("half-typed words split: $bad", bad.isEmpty())
    }

    @Test fun numberRowSlipsOnTheRealDictionary() {
        val host = HostDictionary.open()
        assumeTrue(host != null); host!!
        val map = NumberRowSlip.below("1234567890".mapIndexed { i, d -> d to i * 10f }, "qwertyuiop".mapIndexed { i, c -> c to i * 10f })
        val isW = { w: String -> host.isValid(w) }
        val fr = { w: String -> host.dict.getFrequency(w) }
        assertEquals("deep dive", NumberRowSlip.correction("deepd8ve", map, isW, fr))
        assertEquals("hello", NumberRowSlip.correction("h3llo", map, isW, fr))
        assertEquals("something", NumberRowSlip.correction("someth8ng", map, isW, fr))
        // Every everyday word with one top-row letter typed as the digit above it
        val back = map.entries.associate { (d, l) -> l to d }
        var cases = 0; var right = 0
        for (w in words(text).distinct().filter { it.length >= 3 }) for (k in 1 until w.length - 1) {
            val d = back[w[k]] ?: continue
            cases++
            if (NumberRowSlip.correction(w.substring(0, k) + d + w.substring(k + 1), map, isW, fr) == w) right++
        }
        println("NUMBERROW right=$right of $cases")
        assertTrue(right >= cases * 0.98)
    }

    @Test fun apostropheWordsTypedWithoutTheApostrophe() {
        val host = HostDictionary.open()
        assumeTrue(host != null); host!!
        val isW = { w: String -> host.isValid(w) }
        val fr = { w: String -> host.dict.getFrequency(w) }
        val all = ArrayList<String>()
        var token = 0
        do {
            val r = host.dict.getNextWordProperty(token)
            r.mWordProperty?.mWord?.let { if (it.contains('\'') && it.count { c -> c == '\'' } == 1 && !it.startsWith("'") && !it.endsWith("'")) all.add(it) }
            token = r.mNextToken
        } while (token != 0)
        var cases = 0; var right = 0; val wrong = ArrayList<String>()
        for (w in all) {
            val typed = w.replace("'", "")
            // Lowercase words only: names ("Adele's") typed lowercase are left alone
            if (w.first().isUpperCase() && !w.startsWith("I'")) continue
            if (isW(typed) || isW(typed.lowercase()) || fr(w) < 40) continue
            cases++
            val got = ApostropheFix.find(typed.lowercase(), isW, fr)
            if (got != null && got.equals(w, ignoreCase = true)) right++ else wrong.add("$typed -> $got ($w)")
        }
        println("APOSTROPHE right=$right of $cases wrong=${wrong.take(30)}")
        assertTrue(cases > 50)
        assertTrue(right >= cases * 0.95)
    }
}
