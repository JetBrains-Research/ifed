package org.jetbrains.ifed.tasker.service

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import org.jetbrains.ifed.common.requireEnv
import sun.misc.Signal

fun TaskerContext.Companion.fromEnv() = TaskerContext(
    port = requireEnv("PORT").toInt(),
)

suspend fun main(): Unit = coroutineScope {
    val context = TaskerContext.fromEnv()
    val shutdown = CompletableDeferred<Unit>()
    Signal.handle(Signal("TERM")) {
        shutdown.complete(Unit)
    }

    TaskerServer(context).use { server ->
        server.start()
        shutdown.await()
    }
}
