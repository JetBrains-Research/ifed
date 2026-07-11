package org.jetbrains.ifed.driver.core

import io.temporal.activity.ActivityOptions
import io.temporal.common.RetryOptions
import io.temporal.workflow.Workflow
import org.jetbrains.ifed.executor.api.Constants.Companion.EXECUTION_TASK_QUEUE
import org.jetbrains.ifed.executor.api.ExecutionActivity
import org.jetbrains.ifed.meter.api.temporal.Constants.Companion.METER_TASK_QUEUE
import org.jetbrains.ifed.meter.api.temporal.MetricsActivity
import java.time.Duration

val HEARTBEAT_TIMEOUT: Duration = Duration.ofMinutes(10)
internal fun executor() = Workflow.newActivityStub(
  ExecutionActivity::class.java,
  ActivityOptions.newBuilder()
    .setHeartbeatTimeout(HEARTBEAT_TIMEOUT)
    .setStartToCloseTimeout(HEARTBEAT_TIMEOUT.multipliedBy(100))
    .setTaskQueue(EXECUTION_TASK_QUEUE)
    .build()
)

// bestEffort = at-most-once/fast-fail for the terminal finish (idempotent + eviction backstop); at-least-once for iteration pushes
internal fun metricsStub(bestEffort: Boolean) = Workflow.newActivityStub(
  MetricsActivity::class.java,
  ActivityOptions.newBuilder()
    .setTaskQueue(METER_TASK_QUEUE)
    .setStartToCloseTimeout(Duration.ofSeconds(if (bestEffort) 10 else 30))
    .setScheduleToCloseTimeout(Duration.ofSeconds(if (bestEffort) 10 else 60))
    .setRetryOptions(
      RetryOptions.newBuilder()
        .setInitialInterval(Duration.ofSeconds(1))
        .setMaximumInterval(Duration.ofSeconds(30))
        .setMaximumAttempts(if (bestEffort) 1 else 5)
        .build()
    )
    .build()
)
