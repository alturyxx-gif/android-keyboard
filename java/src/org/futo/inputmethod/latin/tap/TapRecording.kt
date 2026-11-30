package org.futo.inputmethod.latin.tap

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import androidx.datastore.preferences.core.booleanPreferencesKey
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.json.Json
import org.futo.inputmethod.keyboard.Keyboard
import org.futo.inputmethod.keyboard.KeyboardSwitcher
import org.futo.inputmethod.latin.uix.SettingsKey
import org.futo.inputmethod.latin.uix.getSetting
import org.futo.inputmethod.latin.uix.isDirectBootUnlocked
import org.futo.inputmethod.latin.xlm.personal.EncryptedFile
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.GZIPOutputStream

/** "Record my taps for tuning" (Tap plan, Stage 0.1). Off by default. */
val TapRecordingEnabled = SettingsKey(booleanPreferencesKey("tap_recording_enabled"), false)
/** Also record suggestions offered, late fixes, grammar fixes and prediction-bar words (more of your text) */
val TapRecordCorrections = SettingsKey(booleanPreferencesKey("tap_record_corrections"), false)
/** Also record voice transcriptions and how you edited them (whole sentences) */
val TapRecordVoice = SettingsKey(booleanPreferencesKey("tap_record_voice"), false)
/** Delete recordings older than this many days (0 = keep everything) */
val TapRecordKeepDays = SettingsKey(androidx.datastore.preferences.core.intPreferencesKey("tap_record_keep_days"), 0)

/**
 * Hooks called from the input logic for every tapped letter, backspace and committed word.
 * Always updates [TapStats] (numbers only). When recording is on, also keeps labelled taps,
 * encrypted on the phone, for replay testing and tuning (never in private fields).
 */
object TapRecording {
    private const val TAG = "TapRecording"
    private const val FLUSH_EVERY = 40
    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true; explicitNulls = false }

    private val labeler = TapLabeler()
    private val unsaved = ArrayList<TapRecord>()
    private var countLoaded = false
    private val _count = MutableStateFlow(0)
    val count: StateFlow<Int> = _count

    private var cachedKeyboard: Keyboard? = null
    private var cachedBoxes: KeyBoxes? = null

    // ---- extra logging state ----
    /** True while recording is on: key detection keeps its decisions for us (item 6) */
    @Volatile var loggingDecisions = false
        private set
    @Volatile private var recordCorrections = false
    @Volatile private var recordVoice = false
    @Volatile private var keepDays = 0
    @Volatile private var field: String? = null
    /** The kind of field being typed in (set whenever the keyboard opens, recording or not) */
    @JvmStatic fun currentField(): String? = field
    @Volatile private var fieldPrivate = false
    private val timings = TouchTimings()
    private val deletes = DeleteBurst()
    private val voice = VoiceEdits()
    /** Per tap of the word being typed: time since previous tap, press length, size, decision */
    private val wordTaps = WordTaps()
    /** What the prediction bar showed before the current word (item 3) */
    private var nextShown: List<String>? = null
    private var lastSnapshot: Map<String, String>? = null
    /** Reads text before the cursor (set by the input logic), for voice edits */
    @Volatile var textBeforeCursor: ((Int) -> CharSequence?)? = null

    /** Called when the keyboard opens in a field and when settings change. */
    @Volatile private var appContext: Context? = null

    @JvmStatic
    fun onStartInput(context: Context, editorInfo: android.view.inputmethod.EditorInfo?) {
        appContext = context.applicationContext
        val on = context.isDirectBootUnlocked && context.getSetting(TapRecordingEnabled)
        loggingDecisions = on
        recordCorrections = on && context.getSetting(TapRecordCorrections)
        recordVoice = on && context.getSetting(TapRecordVoice)
        keepDays = context.getSetting(TapRecordKeepDays)
        field = editorInfo?.let { FieldType.classify(it.inputType, it.imeOptions) }
        fieldPrivate = editorInfo?.let { isPrivate(it) } ?: false
        synchronized(this) { timings.resetGap(); clearWord(); nextShown = null }
        if (on) maybeSnapshot(context)
    }

    private fun isPrivate(e: android.view.inputmethod.EditorInfo): Boolean {
        val variation = e.inputType and android.text.InputType.TYPE_MASK_VARIATION
        val cls = e.inputType and android.text.InputType.TYPE_MASK_CLASS
        val password = (cls == android.text.InputType.TYPE_CLASS_TEXT && (variation == android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD ||
                variation == android.text.InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD || variation == android.text.InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD)) ||
                (cls == android.text.InputType.TYPE_CLASS_NUMBER && variation == android.text.InputType.TYPE_NUMBER_VARIATION_PASSWORD)
        val incognito = (e.imeOptions and android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING) != 0
        return password || incognito
    }

    private fun clearWord() = wordTaps.clear()

    /** Item 14: settings that affect accuracy, written whenever they change */
    private fun snapshot(context: Context): Map<String, String> {
        val kb = currentKeys()
        val sv = try { org.futo.inputmethod.latin.settings.Settings.getInstance().current } catch (e: Exception) { null }
        return linkedMapOf(
            "app" to org.futo.inputmethod.latin.BuildConfig.VERSION_NAME,
            "contextAware" to TapPredictor.enabled.toString(),
            "strength" to "%.2f".format(TapPredictor.strength),
            "strengthMultiplier" to "%.2f".format(TapKeyFeedback.strengthMultiplier()),
            "keyBoostingSetting" to (sv?.mUseDictionaryKeyBoosting?.toString() ?: "?"),
            "keyBoostingBlocked" to TapPredictor.lastBlockReason,
            "typingModelThreads" to context.getSetting(org.futo.inputmethod.latin.xlm.personal.TypingModelThreads).toString(),
            "personalisationStrength" to "%.2f".format(context.getSetting(org.futo.inputmethod.latin.xlm.personal.PersonalisationStrength)),
            "learnFromTyping" to context.getSetting(org.futo.inputmethod.latin.uix.USE_TRANSFORMER_FINETUNING).toString(),
            "predictorModel" to TapPredictor.statusText(),
            "keyboardSize" to (kb?.let { "${it.width}x${it.height}" } ?: "?"),
            "orientation" to if (context.resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE) "landscape" else "portrait",
            "touchModelTaps" to TapPredictor.touchModel(context).tapsLearned().toString(),
        )
    }

    private fun maybeSnapshot(context: Context) {
        val now = try { snapshot(context) } catch (e: Exception) { return }
        val changed = synchronized(this) {
            if (!SettingsSnapshot.changed(lastSnapshot, now)) false else { lastSnapshot = now; true }
        }
        if (changed) add(context, listOf(event(TapKind.SETTINGS, extra = now)))
    }

    private fun event(kind: String, typed: String = "", word: String = "", source: String = "", x: Int? = null, y: Int? = null,
                      mode: String? = null, n: Int? = null, extra: Map<String, String>? = null, offered: List<String>? = null,
                      slot: Int? = null, before: String? = null) =
        TapRecord(time = System.currentTimeMillis(), kind = kind, typed = typed, word = word, source = source,
            tapX = emptyList(), tapY = emptyList(), keys = EMPTY_KEYS, field = field, x = x, y = y, mode = mode, n = n,
            extra = extra, offered = offered, slot = slot, before = before)

    private val EMPTY_KEYS = KeyBoxes(0, 0, "", emptyList(), emptyList(), emptyList(), emptyList())

    private fun on(context: Context) = loggingDecisions && !fieldPrivate

    /** Item 9: a burst of backspaces ends when you do something else */
    private fun endDeletes(context: Context) {
        val r = synchronized(this) { deletes.end() } ?: return
        if (on(context)) add(context, listOf(event(TapKind.DELETE, mode = r.mode, n = r.count,
            extra = mapOf("intoFinishedWord" to r.intoFinishedWord.toString()))))
    }

    // ---- touch hooks (item 7, 8) ----
    @JvmStatic
    fun onTouchDown(pointer: Int, time: Long, x: Int, y: Int, size: Float) {
        if (!loggingDecisions) return
        synchronized(this) { timings.onDown(pointer, time, x, y, size) }
    }

    @JvmStatic
    fun onTouchUp(pointer: Int, time: Long) {
        if (!loggingDecisions) return
        synchronized(this) { timings.onUp(pointer, time) }
    }

    /** A tap that typed nothing (in a gap or margin) */
    @JvmStatic
    fun onDeadTap(x: Int, y: Int) {
        val context = appContext ?: return
        if (!on(context)) return
        add(context, listOf(event(TapKind.DEAD, x = x, y = y)))
    }

    /** Where you hit the space bar (and whether key detection turned a letter tap into space) */
    @JvmStatic
    fun onSpaceTap(context: Context, x: Int, y: Int) {
        endDeletes(context)
        val dec = TapKeyResolver.takeDecision(x, y)
        synchronized(this) { timings.take(x, y); timings.resetGap() }
        if (!on(context) || x < 0) return
        add(context, listOf(event(TapKind.SPACE, x = x, y = y, mode = dec)))
    }

    // ---- item 4: live grammar ----
    @JvmStatic
    fun onGrammar(context: Context, original: String, replacement: String, mode: String) {
        if (!on(context) || !recordCorrections) return
        add(context, listOf(event(TapKind.GRAMMAR, typed = original, word = replacement, mode = mode)))
    }

    // ---- item 10: voice ----
    @JvmStatic
    fun onVoiceListen() { synchronized(this) { voice.onListenStart() } }

    @JvmStatic
    fun onVoiceCommitted(context: Context, text: String) {
        val prev = synchronized(this) { voice.onCommitted(text) }
        prev?.let { writeVoice(context, it) }
    }

    private fun checkVoice(context: Context, force: Boolean) {
        val done = synchronized(this) { if (force || voice.isQuiet()) voice.finish() else null } ?: return
        writeVoice(context, done)
    }

    private fun writeVoice(context: Context, d: VoiceEdits.Done) {
        if (!on(context) || !recordVoice) return
        // What the text looks like now (only read when you edited it)
        val after = if (d.edited) try { textBeforeCursor?.invoke(d.transcript.length + 40)?.toString() } catch (e: Exception) { null } else null
        add(context, listOf(TapRecord(time = d.time, kind = TapKind.VOICE, typed = d.transcript, word = after ?: "",
            source = if (d.edited) "edited" else "kept", tapX = emptyList(), tapY = emptyList(), keys = EMPTY_KEYS, field = field,
            extra = mapOf("listenMs" to d.listenMs.toString(), "backspaces" to d.backspaces.toString(), "typed" to d.typed.toString()))))
    }

    // ---- item 11: swipe outcomes ----
    fun onSwipeOutcome(context: Context, time: Long, inserted: String, kept: String, outcome: String) {
        if (!on(context)) return
        add(context, listOf(TapRecord(time = time, kind = TapKind.SWIPE, typed = inserted, word = kept, source = outcome,
            tapX = emptyList(), tapY = emptyList(), keys = EMPTY_KEYS, field = field)))
    }

    // ---- item 15: daily personal model check (numbers only) ----
    fun onModelCheck(context: Context, numbers: Map<String, String>) {
        if (!(context.isDirectBootUnlocked && context.getSetting(TapRecordingEnabled))) return
        add(context, listOf(TapRecord(time = System.currentTimeMillis(), kind = TapKind.MODEL, typed = "", word = "", source = "",
            tapX = emptyList(), tapY = emptyList(), keys = EMPTY_KEYS, extra = numbers)))
    }

    private fun dir(context: Context) = File(context.filesDir, "tap-recordings").apply { mkdirs() }
    private fun countFile(context: Context) = File(dir(context), "count.txt")

    private fun recording(context: Context) =
        context.isDirectBootUnlocked && context.getSetting(TapRecordingEnabled)

    /** Letter keys of the current keyboard (cached per keyboard). */
    @JvmStatic
    fun currentKeys(): KeyBoxes? = synchronized(this) {
        val kb = KeyboardSwitcher.getInstance()?.keyboard ?: return null
        if (kb === cachedKeyboard) return cachedBoxes
        val keys = kb.sortedKeys.filter { Character.isLetter(it.code) }
            .distinctBy { Character.toLowerCase(it.code) }
        cachedKeyboard = kb
        val sp = kb.sortedKeys.firstOrNull { it.code == ' '.code }
        cachedBoxes = if (keys.size < 10) null else KeyBoxes(
            width = kb.mBaseWidth, height = kb.mBaseHeight,
            letters = keys.joinToString("") { Character.toString(Character.toLowerCase(it.code)) },
            x = keys.map { it.x }, y = keys.map { it.y }, w = keys.map { it.width }, h = keys.map { it.height },
            space = sp?.let { listOf(it.x, it.y, it.width, it.height) } ?: emptyList(),
        )
        cachedBoxes
    }

    private fun words(prev: String?): List<String> =
        prev?.split(' ')?.filter { it.isNotBlank() && it != "<S>" }?.takeLast(10) ?: emptyList()

    // ---- hooks (called from InputLogic) ----

    @JvmStatic
    fun onLetter(context: Context, codePoint: Int, x: Int, y: Int, index: Int, prevWords: String?, isPrivate: Boolean,
                 predictions: Array<String>?) {
        TapStats.onLetter(context)
        TapKeyFeedback.onLetterTyped(context)
        endDeletes(context)
        synchronized(this) { voice.onLetter() }
        if (loggingDecisions) {
            val dec = TapKeyResolver.takeDecision(x, y)
            synchronized(this) {
                if (index == 0) nextShown = predictions?.toList()
                val t = timings.take(x, y)
                wordTaps.onLetter(index, WordTaps.Tap(t?.sincePrevious ?: -1, t?.duration ?: -1, t?.size ?: -1f, dec ?: ""))
            }
        }
        if (isPrivate || !Character.isLetter(codePoint)) return
        val fix = synchronized(this) {
            labeler.onLetterTyped(codePoint.toChar(), x, y, index, System.currentTimeMillis(), words(prevWords), currentKeys())
        } ?: return
        TapStats.onMidWordFix(context)
        currentKeys()?.let { TapPredictor.learnFix(context, fix.word[0], fix.tapX[0], fix.tapY[0], it) }
        if (recording(context)) add(context, listOf(fix))
    }

    /** Space typed while a word was being composed (index = letters in the word). */
    @JvmStatic
    fun onSpace(context: Context, index: Int, isPrivate: Boolean) {
        TapKeyFeedback.onSpaceTyped(context)
        if (isPrivate) return
        val fix = synchronized(this) { labeler.onSpaceTyped(index, System.currentTimeMillis(), emptyList(), currentKeys()) } ?: return
        TapStats.onMidWordFix(context)
        if (recording(context)) add(context, listOf(fix))
    }

    @JvmStatic
    fun onBackspace(context: Context, composing: Boolean, deletedCodePoint: Int, x: Int, y: Int, index: Int, prefix: String,
                    repeat: Boolean, wholeWords: Boolean) {
        TapStats.onBackspace(context)
        TapKeyFeedback.onBackspace(context)
        synchronized(this) {
            deletes.onBackspace(repeat, wholeWords, composing)
            voice.onBackspace()
        }
        synchronized(this) {
            if (composing) {
                if (deletedCodePoint > 0 && x >= 0) labeler.onLetterDeleted(deletedCodePoint.toChar(), x, y, index, prefix)
            } else {
                labeler.onEditCommitted()
            }
        }
    }

    @JvmStatic
    fun onCommit(context: Context, typed: String, committed: String, manualPick: Boolean, isBatch: Boolean,
                 tapX: IntArray, tapY: IntArray, prevWords: String?, isPrivate: Boolean,
                 autocorrectCandidate: String?, shown: Array<String>?, predictionsShown: Boolean) {
        endDeletes(context)
        checkVoice(context, false)
        // Item 3: a word picked straight from the prediction bar (nothing typed)
        if (typed.isEmpty() && manualPick && predictionsShown && shown != null && !isPrivate && on(context)) {
            val (outcome, slot) = NextWordOutcome.of(shown.toList(), committed, tapped = true)
            add(context, listOf(event(TapKind.NEXT, word = committed, mode = outcome, slot = slot, offered = shown.toList())))
        }
        if (isBatch) return // swipes are recorded separately
        TapStats.onWord(context, autocorrected = !manualPick && !committed.equals(typed, ignoreCase = true))
        if (isPrivate) { synchronized(this) { labeler.onEditCommitted() }; return }
        // Remember autocorrections, so tapping the word later can offer what you typed
        if (!manualPick && typed.isNotEmpty()) RecentAutocorrections.onAutocorrected(committed, typed, words(prevWords).lastOrNull())
        val keys = currentKeys() ?: return
        // Stage 2: learn where you tap from letters that went in as meant
        if (committed.length == typed.length && typed.length == tapX.size) {
            TapPredictor.learnTouch(context, committed, tapX, tapY, keys, typed)
        }
        val ctx = words(prevWords)
        val extras = if (!loggingDecisions) null else synchronized(this) {
            val taps = wordTaps.take(typed.length)?.takeIf { it.size == tapX.size }
            val list = shown?.toList()
            TapRecord(time = 0, kind = "", typed = "", word = "", source = "", tapX = emptyList(), tapY = emptyList(), keys = EMPTY_KEYS,
                lang = if (org.futo.inputmethod.latin.xlm.grammar.RomanUrdu.isMostlyRomanUrdu((ctx + committed).joinToString(" "))) "ur" else "en",
                field = field,
                tapT = taps?.map { it.since }, tapDur = taps?.map { it.duration },
                tapSize = taps?.map { it.size }, dec = taps?.map { it.decision },
                offered = list?.let { listOf(autocorrectCandidate ?: "") + it },
                slot = if (list != null) (if (manualPick) list.indexOfFirst { it == committed } else -1) else null,
            )
        }
        // Item 3: the word was typed although (or while) the prediction bar showed words
        val shownBefore = synchronized(this) { nextShown.also { nextShown = null } }
        if (shownBefore != null && shownBefore.isNotEmpty() && on(context)) {
            val (outcome, slot) = NextWordOutcome.of(shownBefore, committed, tapped = false)
            add(context, listOf(event(TapKind.NEXT, word = committed, mode = outcome, slot = slot, offered = shownBefore)))
        }
        val out = synchronized(this) {
            labeler.onCommit(TapCommit(System.currentTimeMillis(), typed, committed, manualPick,
                tapX, tapY, ctx, keys, extras))
        }
        if (recording(context)) add(context, out)
        if (recording(context) && TapPredictor.lastBlockReason != lastSnapshot?.get("keyBoostingBlocked")) maybeSnapshot(context)
    }

    @JvmStatic
    fun onRevert(context: Context) {
        RecentAutocorrections.onReverted()
        TapStats.onReverted(context)
        val out = synchronized(this) { labeler.onRevert() }
        if (recording(context)) add(context, out)
    }

    @JvmStatic
    fun onFinishInput(context: Context) {
        endDeletes(context)
        checkVoice(context, true)
        val out = synchronized(this) { labeler.onFinishInput() }
        if (recording(context)) add(context, out)
        TapStats.save(context)
        if (synchronized(this) { unsaved.isNotEmpty() }) flushInBackground(context)
    }

    // ---- storage ----

    fun ensureCountLoaded(context: Context) = synchronized(this) {
        if (countLoaded) return@synchronized
        val saved = try { countFile(context).takeIf { it.isFile }?.readText()?.trim()?.toInt() } catch (e: Exception) { null }
        _count.value = (saved ?: 0) + unsaved.size
        countLoaded = true
    }

    /** Removes what the "Record corrections" switch covers when it's off (pure, tested). */
    fun applySwitches(r: TapRecord, corrections: Boolean): TapRecord? {
        if (corrections) return r
        return when (r.kind) {
            TapKind.REPLACE, TapKind.GRAMMAR -> null
            TapKind.NEXT -> r.copy(word = "", offered = null)
            else -> if (r.offered == null && r.before == null && r.slot == null) r else r.copy(offered = null, slot = null, before = null)
        }
    }

    private fun add(context: Context, raw: List<TapRecord>) {
        val records = raw.mapNotNull { applySwitches(it, recordCorrections) }
        if (records.isEmpty()) return
        ensureCountLoaded(context)
        val flushNow = synchronized(this) {
            unsaved.addAll(records)
            _count.value += records.size
            unsaved.size >= FLUSH_EVERY
        }
        if (flushNow) flushInBackground(context)
    }

    private fun flushInBackground(context: Context) {
        val app = context.applicationContext
        Thread {
            try { flush(app) } catch (e: Throwable) { Log.e(TAG, "Saving taps failed", e) }
        }.apply { priority = Thread.MIN_PRIORITY }.start()
    }

    fun flush(context: Context) {
        val batch = synchronized(this) {
            if (unsaved.isEmpty()) return
            ArrayList(unsaved).also { unsaved.clear() }
        }
        val text = batch.joinToString("\n") { json.encodeToString(TapRecord.serializer(), it) }
        prune(context)
        val chunk = File(dir(context), "chunk_${System.currentTimeMillis()}_${batch.size}.enc")
        if (!EncryptedFile.write(chunk, text)) {
            synchronized(this) { unsaved.addAll(0, batch) }
            return
        }
        synchronized(this) {
            val saved = (_count.value - unsaved.size).coerceAtLeast(0)
            try { countFile(context).writeText(saved.toString()) } catch (_: Exception) { }
        }
    }

    fun readAll(context: Context): List<TapRecord> {
        flush(context)
        val out = ArrayList<TapRecord>()
        dir(context).listFiles { f -> f.name.startsWith("chunk_") }?.sortedBy { it.name }?.forEach { f ->
            val text = EncryptedFile.read(f) ?: return@forEach
            text.lineSequence().filter { it.isNotBlank() }.forEach { line ->
                try { out.add(json.decodeFromString(TapRecord.serializer(), line)) } catch (_: Exception) { }
            }
        }
        return out
    }

    fun deleteAll(context: Context) = synchronized(this) {
        unsaved.clear()
        labeler.onFinishInput()
        dir(context).listFiles()?.forEach { it.delete() }
        _count.value = 0
        countLoaded = true
    }

    /** Deletes chunks older than "keep" days (0 = keep everything). */
    private fun prune(context: Context) {
        val days = keepDays
        if (days <= 0) return
        val cutoff = System.currentTimeMillis() - days * 86_400_000L
        val removed = chunks(context).filter { (chunkTime(it) ?: Long.MAX_VALUE) < cutoff }
        if (removed.isEmpty()) return
        val n = removed.sumOf { chunkCount(it) }
        removed.forEach { it.delete() }
        synchronized(this) {
            _count.value = (_count.value - n).coerceAtLeast(0)
            try { countFile(context).writeText((_count.value - unsaved.size).coerceAtLeast(0).toString()) } catch (_: Exception) { }
        }
    }

    private fun chunks(context: Context): List<File> =
        dir(context).listFiles { f -> f.name.startsWith("chunk_") }?.sortedBy { it.name } ?: emptyList()
    fun chunkTime(f: File): Long? = f.name.removePrefix("chunk_").substringBefore('_').toLongOrNull()
    private fun chunkCount(f: File): Int = f.name.substringAfterLast('_').substringBefore('.').toIntOrNull() ?: 0
    private fun exportedFile(context: Context) = File(dir(context), "exported.txt")

    /** Chunks to export: all, or only those not exported before (pure, tested). */
    fun chunksToExport(all: List<String>, alreadyExported: Set<String>, newOnly: Boolean): List<String> =
        if (newOnly) all.filter { it !in alreadyExported } else all

    data class ExportResult(val where: String?, val records: Int, val bytes: Long, val cancelled: Boolean)

    /**
     * Writes recorded taps to Downloads as futo-taps-<date>.jsonl.gz, reporting progress (0..1).
     * [newOnly]: only what wasn't exported before.
     */
    fun export(context: Context, newOnly: Boolean, onProgress: (Float) -> Unit = {}, cancelled: () -> Boolean = { false }): ExportResult {
        flush(context)
        val exported = try { exportedFile(context).takeIf { it.isFile }?.readLines()?.toSet() ?: emptySet() } catch (e: Exception) { emptySet() }
        val all = chunks(context)
        val names = chunksToExport(all.map { it.name }, exported, newOnly).toSet()
        val todo = all.filter { it.name in names }
        if (todo.isEmpty()) return ExportResult(null, 0, 0, false)
        val name = "futo-taps-" + SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date()) + (if (newOnly) "-new" else "") + ".jsonl.gz"
        var uri: android.net.Uri? = null
        var file: File? = null
        var records = 0
        try {
            val raw = if (Build.VERSION.SDK_INT >= 29) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, name)
                    put(MediaStore.Downloads.MIME_TYPE, "application/gzip")
                    put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                }
                uri = context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return ExportResult(null, 0, 0, false)
                context.contentResolver.openOutputStream(uri!!) ?: return ExportResult(null, 0, 0, false)
            } else {
                @Suppress("DEPRECATION")
                File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), name).also { file = it }.outputStream()
            }
            val counting = CountingStream(raw)
            GZIPOutputStream(counting).bufferedWriter().use { w ->
                todo.forEachIndexed { i, f ->
                    if (cancelled()) throw ExportCancelled()
                    val text = EncryptedFile.read(f)
                    if (text != null) {
                        text.lineSequence().filter { it.isNotBlank() }.forEach { line -> w.write(line); w.write("\n"); records++ }
                    }
                    onProgress((i + 1f) / todo.size)
                }
            }
            // Remember what's been exported (for "export new only")
            try { exportedFile(context).appendText(todo.joinToString("") { it.name + "\n" }) } catch (_: Exception) { }
            return ExportResult("Downloads/$name", records, counting.count, false)
        } catch (e: ExportCancelled) {
            uri?.let { try { context.contentResolver.delete(it, null, null) } catch (_: Exception) { } }
            file?.delete()
            return ExportResult(null, 0, 0, true)
        } catch (e: Exception) {
            Log.e(TAG, "Export failed", e)
            uri?.let { try { context.contentResolver.delete(it, null, null) } catch (_: Exception) { } }
            return ExportResult(null, 0, 0, false)
        }
    }

    private class ExportCancelled : Exception()
    private class CountingStream(private val out: java.io.OutputStream) : java.io.FilterOutputStream(out) {
        var count = 0L
        override fun write(b: Int) { out.write(b); count++ }
        override fun write(b: ByteArray, off: Int, len: Int) { out.write(b, off, len); count += len }
    }
}
