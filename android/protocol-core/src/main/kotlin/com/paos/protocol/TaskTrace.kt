package com.paos.protocol

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ThreadContextElement
import kotlinx.coroutines.TimeoutCancellationException
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Local diagnostics only. Neither the operation name nor request or response data are retained. */
enum class TraceStage {
    TASK, RUN, ROUTE, CANDIDATES, EXPANSION, INVENTORY, INVENTORY_HIT,
    CONNECTION_HIT, CONNECTION_MISS, RECOVERY, BIND, PACKAGE_VERIFY, DESCRIBE, LIST,
    IPC_QUEUE, IPC, RPC_DESCRIBE, RPC_LIST, RPC_CALL, MODEL, PLAN, AUTHORIZE, APPROVAL,
    GENERATION, MANIFEST, MANIFEST_HIT, SOURCE, EXECUTION, LEDGER, RECEIPT, GOAL, PRESENT,
    DECODE, DEFINITION_HASH, OUTCOME, EXTERNAL, DISPATCH, HISTORY, REQUIREMENTS, CATALOG
}

enum class TraceResult { OK, ERROR, TIMEOUT, CANCELLED, REJECTED, UNAVAILABLE, UNKNOWN, STALE, NOT_SENT, UNVERIFIED, WITHHELD, REPLAYED }

/** Spans overlap. Relative timestamps support comparisons without exposing wall time. */
data class TraceSample(
    val stage: TraceStage, val offsetNs: Long, val elapsedNs: Long, val result: TraceResult,
    val requestBytes: Int, val responseBytes: Int
)

/**
 * Install one recorder with withContext for a single measured operation. This is
 * opt-in, bounded and not retained by the runtime. No global sink or log output.
 */
class TaskTrace : ThreadContextElement<TaskTrace?>, AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<TaskTrace> {
        private val local = ThreadLocal<TaskTrace>()
        fun current(): TaskTrace? = local.get()
    }

    private val origin = System.nanoTime()
    private val samples = ArrayList<TraceSample>()
    @Volatile var dropped: Int = 0
        private set

    override fun updateThreadContext(context: CoroutineContext): TaskTrace? =
        current().also { local.set(this) }

    override fun restoreThreadContext(context: CoroutineContext, oldState: TaskTrace?) {
        if (oldState == null) local.remove() else local.set(oldState)
    }

    @Synchronized fun record(
        stage: TraceStage, nanos: Long, result: TraceResult = TraceResult.OK,
        requestBytes: Int = 0, responseBytes: Int = 0
    ) {
        if (samples.size >= 1024) { dropped++; return }
        val duration = nanos.coerceAtLeast(0L)
        samples += TraceSample(stage, (System.nanoTime() - origin - duration).coerceAtLeast(0L),
            duration, result, requestBytes, responseBytes)
    }

    @Synchronized fun snapshot(): List<TraceSample> = samples.toList()
}

inline fun <T> traceStage(stage: TraceStage, block: () -> T): T {
    val recorder = TaskTrace.current()
    val start = if (recorder != null) System.nanoTime() else 0L
    var result = TraceResult.OK
    try {
        return block()
    } catch (failure: Throwable) {
        result = when (failure) {
            is TimeoutCancellationException -> TraceResult.TIMEOUT
            is CancellationException -> TraceResult.CANCELLED
            else -> TraceResult.ERROR
        }
        throw failure
    } finally {
        recorder?.record(stage, System.nanoTime() - start, result)
    }
}
