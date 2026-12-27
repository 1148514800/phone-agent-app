package com.paos.gateway

import com.paos.protocol.TaskTrace
import com.paos.protocol.TraceStage
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Test

/** Keep profiled runs separate from the uninstrumented paired task results. */
class TaskTraceTest {
    @Test fun traceTasks() = runBlocking {
        val rounds = System.getenv("PAOS_TRACE_ROUNDS")?.toInt()?.coerceIn(1, 100) ?: 1
        TaskComparisonTest().runPairs(rounds) { name, warm, round, action ->
            val trace = TaskTrace()
            val ok = withContext(trace) { action() }
            val events = trace.snapshot()
            check(trace.dropped == 0 && events.any { it.stage == TraceStage.TASK })
            if (round > 0) {
                val fields = events.joinToString(" ") {
                    "${it.stage},${it.offsetNs},${it.elapsedNs},${it.result},${it.requestBytes},${it.responseBytes}"
                }
                println("PAOS_TRACE $name $warm $round $ok $fields")
            }
            ok
        }
    }
}
