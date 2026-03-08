package org.jetbrains.ifed.common.std

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import sun.misc.Signal

fun awaitTermSignal() {
  val shutdown = CompletableDeferred<Unit>()
  val handler = sun.misc.SignalHandler { shutdown.complete(Unit) }
  Signal.handle(Signal("TERM"), handler)
  Signal.handle(Signal("INT"), handler)
  runBlocking { shutdown.await() }
}
