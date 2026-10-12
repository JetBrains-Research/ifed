package org.jetbrains.ifed.driver.core

import io.temporal.activity.ActivityOptions
import io.temporal.common.RetryOptions
import io.temporal.workflow.Workflow
import org.jetbrains.ifed.executor.api.Constants.Companion.EXECUTION_TASK_QUEUE
import org.jetbrains.ifed.executor.api.ExecutionActivity
import org.jetbrains.ifed.meter.api.temporal.Constants.Companion.METER_TASK_QUEUE
import org.jetbrains.ifed.meter.api.temporal.MetricsActivity
import java.time.Duration

val HEARTBEAT_TIMEOUT: Duration = Duration.ofSeconds(30)
private val LEGACY_HEARTBEAT_TIMEOUT: Duration = Duration.ofMinutes(10)
private val EXECUTOR_ATTEMPT_TIMEOUT: Duration = Duration.ofMinutes(1000)

private const val EXECUTOR_MAX_ATTEMPTS = 10
internal fun executor(): ExecutionActivity {
  val heartbeatTimeout = if (
    Workflow.getVersion("executor-heartbeat-v1", Workflow.DEFAULT_VERSION, 1) == Workflow.DEFAULT_VERSION
  ) LEGACY_HEARTBEAT_TIMEOUT else HEARTBEAT_TIMEOUT
  return Workflow.newActivityStub(
    ExecutionActivity::class.java,
    ActivityOptions.newBuilder()
      .setHeartbeatTimeout(heartbeatTimeout)
      .setStartToCloseTimeout(EXECUTOR_ATTEMPT_TIMEOUT)
      .setTaskQueue(EXECUTION_TASK_QUEUE)
      .setRetryOptions(
        RetryOptions.newBuilder()
          .setInitialInterval(Duration.ofSeconds(2))
          .setBackoffCoefficient(2.0)
          .setMaximumInterval(Duration.ofMinutes(1))
          .setMaximumAttempts(EXECUTOR_MAX_ATTEMPTS)
          .build()
      )
      .build()
  )
}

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
