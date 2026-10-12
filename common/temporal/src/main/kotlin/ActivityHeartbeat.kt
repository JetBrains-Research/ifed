package org.jetbrains.ifed.common.temporal

import io.temporal.activity.Activity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

fun <T> withActivityHeartbeat(block: suspend CoroutineScope.() -> T): T {
  val context = try {
    Activity.getExecutionContext()
  } catch (_: IllegalStateException) {
    null
  }
  return runBlocking(Dispatchers.IO) {
    val timeoutMs = context?.info?.heartbeatTimeout?.toMillis() ?: 0L
    if (timeoutMs == 0L) return@runBlocking block()
    val intervalMs = minOf(5_000L, maxOf(1L, timeoutMs / 5))
    coroutineScope {
      val heartbeats = launch {
        while (isActive) {
          context!!.heartbeat(null)
          delay(intervalMs)
        }
      }
      try {
        block()
      } finally {
        heartbeats.cancel()
      }
    }
  }
}
