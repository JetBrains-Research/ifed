package org.jetbrains.ifed.common.std

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import sun.misc.Signal

class Term {
    private val shutdown = CompletableDeferred<Unit>()

    init {
        Signal.handle(Signal("TERM")) {
            shutdown.complete(Unit)
        }
    }

    fun await() = runBlocking { shutdown.await() }
}