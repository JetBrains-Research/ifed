package org.jetbrains.ifed.tasker.service

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import org.jetbrains.ifed.common.requireEnv
import org.jetbrains.ifed.tasker.temporal.TemporalContext
import org.jetbrains.ifed.tasker.temporal.TemporalCore
import sun.misc.Signal

fun TaskerContext.Companion.fromEnv() = TaskerContext(
    port = requireEnv("PORT").toInt(),
    workflowServer = requireEnv("WORKFLOW_SERVER"),
)

private const val TASK_WORKFLOW_QUEUE = "computation-task-queue"

suspend fun main(): Unit = coroutineScope {
    val context = TaskerContext.fromEnv()
    val shutdown = CompletableDeferred<Unit>()
    Signal.handle(Signal("TERM")) {
        shutdown.complete(Unit)
    }

    val temporalCtx = TemporalContext(context.workflowServer, TASK_WORKFLOW_QUEUE)
    TemporalCore(temporalCtx).use { core ->
        TaskerServer(core, context.port).use {
            shutdown.await()
        }
    }
}
