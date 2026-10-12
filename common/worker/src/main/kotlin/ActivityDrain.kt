package org.jetbrains.ifed.common.worker

import io.temporal.common.interceptors.ActivityInboundCallsInterceptor
import io.temporal.common.interceptors.ActivityInboundCallsInterceptorBase
import io.temporal.common.interceptors.WorkerInterceptorBase
import io.temporal.failure.ApplicationFailure
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

internal class ActivityDrain : WorkerInterceptorBase() {
  private val lock = ReentrantLock()
  private val idle = lock.newCondition()
  private var draining = false
  private var active = 0

  override fun interceptActivity(next: ActivityInboundCallsInterceptor): ActivityInboundCallsInterceptor =
    object : ActivityInboundCallsInterceptorBase(next) {
      override fun execute(input: ActivityInboundCallsInterceptor.ActivityInput): ActivityInboundCallsInterceptor.ActivityOutput {
        lock.withLock {
          if (draining) throw ApplicationFailure.newFailure("Worker is draining", "WorkerDraining")
          active++
        }
        try {
          return super.execute(input)
        } finally {
          lock.withLock {
            active--
            if (active == 0) idle.signalAll()
          }
        }
      }
    }

  fun drain(timeoutSeconds: Long): Boolean = lock.withLock {
    draining = true
    var remaining = TimeUnit.SECONDS.toNanos(timeoutSeconds)
    while (active > 0 && remaining > 0) remaining = idle.awaitNanos(remaining)
    active == 0
  }
}
