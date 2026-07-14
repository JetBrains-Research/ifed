package org.jetbrains.ifed.driver.core

import io.temporal.activity.ActivityOptions
import io.temporal.workflow.Workflow
import org.jetbrains.ifed.driver.api.temporal.RoundCatalogActivity
import org.jetbrains.ifed.executor.api.Constants.Companion.EXECUTION_TASK_QUEUE
import org.jetbrains.ifed.executor.api.ExecutionActivity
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

/** Durable round-manifest activity (short IO). Inherits the task workflow's task queue
 * (DRIVER_TASK_QUEUE in production), where the activity impl is registered. */
internal fun roundCatalog() = Workflow.newActivityStub(
  RoundCatalogActivity::class.java,
  ActivityOptions.newBuilder()
    .setStartToCloseTimeout(Duration.ofMinutes(1))
    .build()
)
