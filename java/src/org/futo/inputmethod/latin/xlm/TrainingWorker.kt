package org.futo.inputmethod.latin.xlm

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.PowerManager
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.compose.runtime.mutableStateOf
import androidx.core.app.NotificationCompat
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequest
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.futo.inputmethod.latin.R
import org.futo.inputmethod.latin.uix.USE_TRANSFORMER_FINETUNING
import org.futo.inputmethod.latin.uix.getSetting
import org.futo.inputmethod.latin.uix.isDirectBootUnlocked
import org.futo.inputmethod.latin.xlm.personal.GeneralEnglishCheck
import org.futo.inputmethod.latin.xlm.personal.PersonalAdapterFiles
import org.futo.inputmethod.latin.xlm.personal.PersonalisationStore
import org.futo.inputmethod.latin.xlm.personal.TrainingDataBuilder
import org.futo.inputmethod.latin.xlm.personal.EverydayEnglish
import org.futo.inputmethod.latin.xlm.personal.TrainingPlan
import org.futo.inputmethod.latin.xlm.personal.TrainingRunRecord
import java.io.File
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Personalisation training (Phase 2), rewritten for the custom build.
 *
 * FUTO had this disabled entirely. The new flow:
 *  1. Take the whole rolling typing history (last 60 days), not just the words since the
 *     last run (Stage 2.4)
 *  2. Build weighted training text with longer context; keep Roman Urdu out (2.3, 2.5, 2.6)
 *  3. Measure the current model on held-out words ("before")
 *  4. Train a fresh LoRA adapter, sized to the amount of data (2.5)
 *  5. Measure again with the new adapter ("after")
 *  6. Keep the new adapter only if it isn't worse; the previous one is kept for rollback (2.2)
 *  7. Record the run for the "What it learned" screen (2.1)
 *
 * The base model file is never modified.
 */
class TrainingWorker(val context: Context, val parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    private val TAG = "TrainingWorker"
    private val notificationManager =
        context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    override suspend fun doWork(): Result {
        if(!context.getSetting(USE_TRANSFORMER_FINETUNING)) return Result.success()
        if(!context.isDirectBootUnlocked) return Result.retry()
        // Automatic runs only happen while you're not using the phone (screen off): they keep
        // several cores busy and would make everything stutter, so if the screen turns on during
        // one it stops after the current step. "Train now" starts right away and keeps going
        // with the screen on (stop it from its notification).
        manual = inputData.getBoolean(KEY_MANUAL, false)
        if(phoneInUse()) {
            Log.i(TAG, "Phone in use, training later")
            return Result.retry()
        }

        TrainingWorkerStatus.isTraining.value = true
        try {
            try {
                setForeground(createForegroundInfo("Learning from your typing..."))
            } catch (e: Exception) {
                // Foreground isn't allowed in some states; train anyway
                Log.w(TAG, "Could not start foreground", e)
            }
            val result = train()
            TrainingWorkerStatus.state.emit(result)
        } catch (e: TrainingStoppedException) {
            // Not an error: you started using the phone (or pressed Stop). Nothing was changed;
            // an automatic run tries again later.
            Log.i(TAG, "Training stopped: ${e.message}")
            return if (e.message == "cancelled") Result.success() else Result.retry()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            // Catch everything (incl. Errors): a crash here would make Android retry the job
            // over and over. Record it so the Personalisation screen can show it instead.
            Log.e(TAG, "Training failed", e)
            recordTrainingError(e)
            TrainingWorkerStatus.state.emit(TrainingStateWithModel(TrainingState.FatalError, null))
        } finally {
            TrainingWorkerStatus.isTraining.value = false
        }
        return Result.success()
    }

    /** True when the screen is on (you're using the phone): automatic runs never train then. */
    private var manual = false
    private fun phoneInUse(): Boolean {
        if (manual) return false // you pressed "Train now": it runs whatever the screen does
        val pm = applicationContext.getSystemService(Context.POWER_SERVICE) as PowerManager
        return pm.isInteractive
    }

    /** "Train now" runs as an expedited job, which shows its notification straight away */
    override suspend fun getForegroundInfo(): ForegroundInfo = createForegroundInfo("Learning from your typing...")

    private class TrainingStoppedException(why: String) : Exception(why)

    /** Stops before the next step of work if the phone is in use or the run was cancelled. */
    private fun checkStillAllowed() {
        if (isStopped) throw TrainingStoppedException("cancelled")
        if (phoneInUse()) throw TrainingStoppedException("the phone is in use")
    }

    /**
     * Does the personal adjustment you're using help on what you typed *since* it was trained?
     * Scores those messages with and without it. Numbers only (no text) are kept, on the
     * Personalisation page and in the tap recording.
     */
    private suspend fun dailyModelCheck(modelInfo: ModelInfoLoader, locale: Locale, entries: List<org.futo.inputmethod.latin.xlm.HistoryLogForTraining>,
                                        adapter: File?, modelName: String) {
        if (adapter == null) return
        try {
            val since = PersonalisationStore.runs(applicationContext).filter { it.accepted && it.modelName == modelName }
                .maxOfOrNull { it.timeStamp } ?: return
            // Once a day per adjustment: every automatic attempt used to run it (and load the model
            // twice), e.g. 7 times in 5 hours on the same words while the phone kept being picked up
            val nowSec = System.currentTimeMillis() / 1000
            val recent = PersonalisationStore.modelChecks(applicationContext).lastOrNull()
            if (recent != null && recent["sinceKeptRun"] == since.toString() &&
                nowSec - (recent["time"]?.toLongOrNull() ?: 0L) < DAILY_CHECK_GAP_SECONDS) return
            val lines = org.futo.inputmethod.latin.xlm.personal.TrainingDataBuilder.checkLines(entries, since)
            if (lines.size < 15) return
            // At the adjustment's full strength (not the automatic one), so it can recover
            val with = evaluateWith(modelInfo, locale, lines, adapter, PersonalAdapterFiles.scaleMultiplier(adapter)).personal ?: return
            checkStillAllowed()
            val without = evaluateWith(modelInfo, locale, lines, null).personal ?: return
            val ratio = kotlin.math.exp((with - without).toDouble())
            val numbers = linkedMapOf(
                "words" to lines.size.toString(),
                "sinceKeptRun" to since.toString(),
                "withAdjustment" to "%.4f".format(with),
                "withoutAdjustment" to "%.4f".format(without),
                "timesMoreLikely" to "%.3f".format(ratio),
            )
            PersonalisationStore.addModelCheck(applicationContext, numbers)
            org.futo.inputmethod.latin.tap.TapRecording.onModelCheck(applicationContext, numbers)
            // Lower (or restore) the strength used while typing; reload the keyboard's model if it changed
            if (PersonalisationStore.updateAutoStrength(applicationContext)) ModelPaths.signalReloadModels()
        } catch (e: TrainingStoppedException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Daily model check failed", e)
        }
    }

    private fun recordTrainingError(e: Throwable) {
        try {
            val sw = java.io.StringWriter()
            e.printStackTrace(java.io.PrintWriter(sw))
            java.io.File(applicationContext.noBackupFilesDir, "last_crash.txt").writeText(
                "Personalisation training failed (handled, the app did not crash)\nTime: ${java.util.Date()}\n\n$sw"
            )
            PersonalisationStore.addRun(applicationContext, TrainingRunRecord(
                timeStamp = System.currentTimeMillis() / 1000, modelName = "", examples = 0,
                historyEntries = 0, steps = 0, minutes = 0f, accepted = false,
                note = "Training failed: ${e.javaClass.simpleName}: ${e.message ?: ""}".take(300)
            ))
        } catch (_: Throwable) { }
    }

    /** Average log-probability of each held-out word given its context. Higher = better. */
    private suspend fun evaluate(model: LanguageModel, heldOut: List<String>): Float? {
        var total = 0.0
        var n = 0
        for (line in heldOut) {
            val idx = line.lastIndexOf(' ')
            if (idx <= 0) continue
            val ctx = line.substring(0, idx)
            val word = line.substring(idx + 1)
            val score = model.scoreContinuations(ctx, listOf(word))?.firstOrNull() ?: return null
            if (!score.isFinite()) continue
            total += score
            n++
        }
        return if (n == 0) null else (total / n).toFloat()
    }

    private data class Quality(val personal: Float?, val general: Float?)

    private suspend fun evaluateWith(modelInfo: ModelInfoLoader, locale: Locale, heldOut: List<String>, adapter: File?, multiplier: Float? = null): Quality {
        val lm = LanguageModel(
            applicationContext, null, modelInfo, locale,
            adapterOverride = adapter,
            forceNoAdapter = adapter == null,
            adapterScaleMultiplier = multiplier,
            label = "training check"
        ).also { it.loadReason = "training" }
        return try {
            Quality(
                personal = evaluate(lm, heldOut),
                general = if (locale.language == "en") {
                    evaluate(lm, GeneralEnglishCheck.LINES.map { it.replace('|', ' ') })
                } else null
            )
        } catch (e: Exception) {
            Log.e(TAG, "Evaluation failed", e)
            Quality(null, null)
        } finally {
            lm.closeInternalLocked()
        }
    }

    private suspend fun train(): TrainingStateWithModel {
        PersonalisationStore.ensureLoaded(applicationContext)
        PersonalisationStore.flush(applicationContext)
        val history = PersonalisationStore.snapshot(applicationContext)

        val options = ModelPaths.getModelOptions(applicationContext)
        var lastResult = TrainingStateWithModel(TrainingState.ErrorInadequateData, null)

        for ((language, modelInfo) in options) {
            val entries = history.filter { it.locale == language }
            val data = TrainingDataBuilder.build(
                entries,
                replay = if (language.startsWith("en")) EverydayEnglish.REPLAY else emptyList()
            )
            if (data.train.isEmpty()) continue

            val modelFile = modelInfo.path
            val locale = Locale.forLanguageTag(language)
            TrainingWorkerStatus.state.emit(TrainingStateWithModel(TrainingState.Training, modelFile.nameWithoutExtension))

            val started = System.currentTimeMillis()
            val currentAdapter = PersonalAdapterFiles.activeAdapter(modelFile)
            dailyModelCheck(modelInfo, locale, entries, currentAdapter, modelFile.nameWithoutExtension)
            checkStillAllowed()
            val before = evaluateWith(modelInfo, locale, data.heldOut, currentAdapter)
            val baseGeneral = if (currentAdapter == null) before.general
                else evaluateWith(modelInfo, locale, emptyList(), null).general

            val pending = PersonalAdapterFiles.pendingFor(modelFile)
            pending.delete()

            val builder = AdapterTrainerBuilder(modelFile.absolutePath, pending.absolutePath, "")
            builder.setLossFlow(TrainingWorkerStatus.loss)
            builder.setProgressFlow(TrainingWorkerStatus.progress)
            builder.addExamples(data.train)

            val trainer = try {
                builder.loadAndPrepare()
            } catch (e: InadequateDataException) {
                continue
            }

            // At most 4 threads, at background priority (see below), so the phone stays usable
            val threads = (Runtime.getRuntime().availableProcessors() - 2).coerceIn(2, 4)
            val steps = trainer.setPlan(TrainingPlan.MAX_STEPS, TrainingPlan.CONTEXT_TOKENS, TrainingPlan.BATCH, threads)

            checkStillAllowed()
            val powerManager = applicationContext.getSystemService(Context.POWER_SERVICE) as PowerManager
            val wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "FUTOLatinIME::modelTrainer")
            // Watches the screen (and the notification's Stop button) every second while training
            // runs, and stops it after the current step if you start using the phone
            var stopReason: String? = null
            val watcher = kotlinx.coroutines.CoroutineScope(Dispatchers.Default).launch {
                while (true) {
                    val why = when {
                        isStopped -> "cancelled"
                        phoneInUse() -> "the phone is in use"
                        else -> null
                    }
                    if (why != null) { stopReason = why; trainer.requestStop(); break }
                    kotlinx.coroutines.delay(1000)
                }
            }
            val ok = try {
                withContext(Dispatchers.Default) {
                    wakeLock.acquire(120 * 60 * 1000L)
                    try {
                        trainer.train()
                    } finally {
                        wakeLock.release()
                        trainer.close()
                    }
                }
            } finally {
                watcher.cancel()
            }
            stopReason?.let { throw TrainingStoppedException(it) }
            checkStillAllowed()

            if (!ok || !pending.isFile) {
                PersonalisationStore.addRun(applicationContext, TrainingRunRecord(
                    timeStamp = System.currentTimeMillis() / 1000, modelName = modelFile.nameWithoutExtension,
                    examples = data.train.size, historyEntries = data.usedEntries, steps = steps,
                    minutes = (System.currentTimeMillis() - started) / 60000f,
                    heldOutBefore = before.personal, accepted = false, note = "Training failed"
                ))
                lastResult = TrainingStateWithModel(TrainingState.FatalError, modelFile.nameWithoutExtension)
                continue
            }

            // Keep the new adapter only if (a) your own held-out typing didn't get worse and
            // (b) everyday English didn't get noticeably worse compared to the plain base model.
            // If full strength fails (b), try weaker strengths and keep the strongest that passes.
            fun personalOk(q: Quality) = before.personal == null || q.personal == null || q.personal >= before.personal - 0.05f
            fun generalOk(q: Quality) = baseGeneral == null || q.general == null ||
                    q.general >= baseGeneral - GeneralEnglishCheck.MAX_ALLOWED_DROP
            var after = evaluateWith(modelInfo, locale, data.heldOut, pending, 1f)
            var multiplier = 1f
            if (personalOk(after) && !generalOk(after)) {
                for (m in listOf(0.5f, 0.25f)) {
                    val q = evaluateWith(modelInfo, locale, data.heldOut, pending, m)
                    after = q
                    multiplier = m
                    if (generalOk(q)) break
                }
            }
            val personalOk = personalOk(after)
            val generalOk = generalOk(after)
            val accepted = personalOk && generalOk
            if (accepted) {
                PersonalAdapterFiles.setScaleMultiplier(pending, multiplier)
                PersonalAdapterFiles.promote(modelFile)
                // The automatic strength judged the previous adjustment: a new one starts at full
                // (it was tested on your newest messages just now); the daily checks take over again
                PersonalisationStore.resetAutoStrength(applicationContext)
            } else {
                pending.delete()
            }

            PersonalisationStore.addRun(applicationContext, TrainingRunRecord(
                timeStamp = System.currentTimeMillis() / 1000,
                modelName = modelFile.nameWithoutExtension,
                examples = data.train.size,
                historyEntries = data.usedEntries,
                steps = steps,
                minutes = (System.currentTimeMillis() - started) / 60000f,
                heldOutBefore = before.personal,
                heldOutAfter = after.personal,
                generalBefore = baseGeneral,
                generalAfter = after.general,
                accepted = accepted,
                note = when {
                    accepted && multiplier < 1f -> "Kept at ${(multiplier * 100).toInt()}% of your strength setting (full strength hurt everyday English)"
                    accepted -> ""
                    !personalOk -> "New training made your predictions worse, kept the previous version"
                    else -> "New training hurt general English too much, kept the previous version"
                }
            ))

            ModelPaths.signalReloadModels()
            lastResult = TrainingStateWithModel(TrainingState.Finished, modelFile.nameWithoutExtension)
        }

        return lastResult
    }

    private fun createForegroundInfo(progress: String): ForegroundInfo {
        val title = "Keyboard personalisation"
        val cancel = "Stop"
        val intent = workManager(applicationContext).createCancelPendingIntent(id)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            createChannel()
        }

        val notification = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setContentTitle(title)
            .setTicker(title)
            .setContentText(progress)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setOngoing(true)
            .addAction(android.R.drawable.ic_delete, cancel, intent)
            .build()

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ForegroundInfo(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            ForegroundInfo(NOTIFICATION_ID, notification)
        }
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private fun createChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Model Training Notifications",
            NotificationManager.IMPORTANCE_MIN
        )
        notificationManager.createNotificationChannel(channel)
    }
}

/**
 * FUTO's manifest removes androidx.startup's InitializationProvider (tools:node="remove"), so
 * WorkManager is never initialised automatically and WorkManager.getInstance() throws. Initialise
 * it on first use instead. (Without this, "Train now" crashed and background training was never
 * scheduled.)
 */
private val workManagerLock = Any()
fun workManager(context: Context): WorkManager = synchronized(workManagerLock) {
    try {
        WorkManager.getInstance(context)
    } catch (e: IllegalStateException) {
        try {
            WorkManager.initialize(context.applicationContext, androidx.work.Configuration.Builder().build())
        } catch (_: IllegalStateException) {
            // Already initialised by another thread/process in the meantime
        }
        WorkManager.getInstance(context)
    }
}

private const val WORKER_TAG: String = "TRAINING_WORKER"
private const val PERIODIC_NAME = "personalisation_training"
private const val IMMEDIATE_NAME = "personalisation_training_now"

/**
 * Trains roughly twice a day while the phone is charging, the battery isn't low and the screen
 * is off (checked when the run starts; if the phone is in use it tries again later).
 * (FUTO's version required Android's "device idle", which on many phones almost never happens.)
 */
private const val KEY_MANUAL = "manual"
/** The daily check runs at most this often for the same adjustment (a new kept training resets it) */
private const val DAILY_CHECK_GAP_SECONDS = 20 * 3600L

fun scheduleTrainingWorkerBackground(context: Context) {
    if(!context.isDirectBootUnlocked) return

    val constraints = Constraints.Builder()
        .setRequiresBatteryNotLow(true)
        .setRequiresCharging(true)
        .build()

    val request = PeriodicWorkRequest.Builder(
        TrainingWorker::class.java,
        12L, TimeUnit.HOURS,
    ).addTag(WORKER_TAG).setConstraints(constraints)
        // When the phone was in use: try again in 30 minutes (then 60, 90, ...)
        .setBackoffCriteria(androidx.work.BackoffPolicy.LINEAR, 30L, TimeUnit.MINUTES)
        .build()

    // UPDATE (not KEEP) so phones that already have the schedule get the new retry rule
    workManager(context).enqueueUniquePeriodicWork(
        PERIODIC_NAME, ExistingPeriodicWorkPolicy.UPDATE, request
    )
}

/**
 * "Train now" button: starts right away, screen on or off (it used to wait for the screen to be
 * off, and Android's battery saving then kept postponing it, so it often never ran).
 */
fun scheduleTrainingWorkerImmediately(context: Context, model: ModelInfoLoader? = null, trainingData: String? = null) {
    val workRequest = OneTimeWorkRequestBuilder<TrainingWorker>()
        .setInputData(androidx.work.workDataOf(KEY_MANUAL to true))
        // Run now; if Android's quota for urgent jobs is used up, run as a normal job (still now)
        .setExpedited(androidx.work.OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
        .addTag(WORKER_TAG)
        .build()

    // REPLACE: an older "Train now" still waiting from a previous version must not block this one
    // (the button is disabled while a run is in progress, so this never cancels a running one)
    val policy = if (TrainingWorkerStatus.isTraining.value) ExistingWorkPolicy.KEEP else ExistingWorkPolicy.REPLACE
    workManager(context).enqueueUniqueWork(IMMEDIATE_NAME, policy, workRequest)
}

val NUM_TRAINING_RUNS_KEY = intPreferencesKey("training_runs_count")

const val CHANNEL_ID = "TRAINING"
const val NOTIFICATION_ID = 1

enum class TrainingState {
    None,
    Training,
    ErrorInadequateData,
    Finished,
    FatalError,
}

data class TrainingStateWithModel(
    val state: TrainingState,
    val model: String?
)

enum class LanguageModelFacilitatorRequest {
    ResetModel,
    ClearTrainingLog
}

object TrainingWorkerStatus {
    val state = MutableSharedFlow<TrainingStateWithModel>(replay = 1)
    val lmRequest = MutableSharedFlow<LanguageModelFacilitatorRequest>(replay = 0)
    val isTraining = mutableStateOf(false)

    val loss = MutableSharedFlow<Float>(replay = 4)
    val progress = MutableSharedFlow<Float>(replay = 4)
}
