package org.jetbrains.ifed.driver.core

import io.temporal.activity.ActivityOptions
import io.temporal.workflow.Workflow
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
