package org.futo.inputmethod.latin.xlm

import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.newSingleThreadContext
import kotlinx.coroutines.withContext
import org.futo.inputmethod.annotations.ExternallyReferenced

@OptIn(DelicateCoroutinesApi::class)
val TrainingContext = newSingleThreadContext("AdapterTrainingContext")

class InadequateDataException() : Exception("Inadequate Training Data")

class AdapterTrainer(
    baseModelPath: String,
    checkpointCachePath: String,
    outputModelPath: String,
    weight: Float,
    examples: List<String>,
    val lossFlow: MutableSharedFlow<Float>?,
    val progressFlow: MutableSharedFlow<Float>?
) {
    private external fun openNative(baseModelPath: String, loraCachePath: String, outputModelPath: String, weight: Float): Long
    private external fun closeNative(handle: Long)
    private external fun addExample(handle: Long, example: String)
    private external fun train(handle: Long): Boolean // Long-running function
    private external fun setPlan(handle: Long, maxSteps: Int, ctx: Int, batch: Int, threads: Int): Int
    private external fun requestStopNative(handle: Long)

    /** Asks training to stop after the current step (any thread); nothing is saved. */
    fun requestStop() = synchronized(this) {
        // Under the lock so close() can't free the trainer at the same moment
        if (handle != 0L) requestStopNative(handle)
    }

    /** Returns the number of training steps that will run; [maxSteps] is only an upper limit. */
    fun setPlan(maxSteps: Int, ctx: Int, batch: Int, threads: Int): Int {
        return if(isHandleValid()) setPlan(handle, maxSteps, ctx, batch, threads) else 0
    }

    private var handle: Long = 0L
    private fun isHandleValid() = handle != 0L

    @ExternallyReferenced
    private fun emitProgress(progress: Float) {
        progressFlow?.tryEmit(progress)
    }

    @ExternallyReferenced
    private fun emitLoss(loss: Float) {
        lossFlow?.tryEmit(loss)
    }

    init {
        handle = openNative(baseModelPath, checkpointCachePath, outputModelPath, weight)
        if(!isHandleValid()) {
            throw IllegalArgumentException("Failed to initialize AdapterTrainer with given parameters")
        }

        var numAdded = 0
        examples.forEach {
            if(it.isNotBlank()) {
                addExample(handle, it.trim() + " ")
                numAdded += 1
            }
        }

        if(numAdded == 0) {
            closeNative(handle)
            throw InadequateDataException()
        }
    }

    fun close() = synchronized(this) {
        if (handle != 0L) closeNative(handle)
        handle = 0
    }

    /** Returns true if training succeeded and the adapter file was written. */
    suspend fun train(): Boolean = withContext(TrainingContext) {
        if(!isHandleValid()) throw IllegalStateException("Attempting to train with null handle")
        // Background priority on the training thread itself: the worker threads it starts
        // inherit it, so the keyboard and other apps always come first
        try { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND) } catch (_: Exception) { }
        train(handle)
    }
}

class AdapterTrainerBuilder(val baseModelPath: String, val checkpointPath: String, val outputModelPath: String) {
    private val examples = mutableListOf<String>()
    fun addExamples(newExamples: List<String>) {
        examples.addAll(newExamples)
    }

    private var lossFlow: MutableSharedFlow<Float>? = null
    fun setLossFlow(flow: MutableSharedFlow<Float>) {
        lossFlow = flow
    }

    private var progressFlow: MutableSharedFlow<Float>? = null
    fun setProgressFlow(flow: MutableSharedFlow<Float>) {
        progressFlow = flow
    }

    private var weight = 1.0f;
    fun setWeight(weight: Float) {
        this.weight = weight;
    }

    fun loadAndPrepare(): AdapterTrainer {
        return AdapterTrainer(baseModelPath, checkpointPath, outputModelPath, weight, examples, lossFlow = lossFlow, progressFlow = progressFlow)
    }
}