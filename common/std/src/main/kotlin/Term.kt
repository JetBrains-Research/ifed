package org.jetbrains.ifed.common.std

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import sun.misc.Signal

fun awaitTermSignal() {
    val shutdown = CompletableDeferred<Unit>()
    Signal.handle(Signal("TERM")) {
        shutdown.complete(Unit)
    }

    runBlocking { shutdown.await() }
}