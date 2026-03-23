package org.jetbrains.ifed.common.std

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import sun.misc.Signal
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

private val waiters = CopyOnWriteArrayList<CompletableDeferred<Unit>>()
private val handlersInstalled = AtomicBoolean(false)

fun awaitTermSignal() {
  val waiter = CompletableDeferred<Unit>()
  waiters.add(waiter)
  if (handlersInstalled.compareAndSet(false, true)) {
    val handler = sun.misc.SignalHandler { fireTermSignal() }
    Signal.handle(Signal("TERM"), handler)
    Signal.handle(Signal("INT"), handler)
  }
  try {
    runBlocking { waiter.await() }
  } finally {
    waiters.remove(waiter)
  }
}

fun fireTermSignal() {
  waiters.forEach { it.complete(Unit) }
}
