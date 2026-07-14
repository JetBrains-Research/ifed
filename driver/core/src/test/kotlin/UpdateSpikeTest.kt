package org.jetbrains.ifed.driver.core

import io.temporal.activity.ActivityInterface
import io.temporal.activity.ActivityOptions
import io.temporal.client.UpdateOptions
import io.temporal.client.WorkflowClient
import io.temporal.client.WorkflowStub
import io.temporal.client.WorkflowUpdateException
import io.temporal.client.WorkflowUpdateStage
import io.temporal.failure.ApplicationFailure
import io.temporal.testing.TestWorkflowEnvironment
import io.temporal.testing.TestWorkflowExtension
import io.temporal.worker.Worker
import io.temporal.workflow.QueryMethod
import io.temporal.workflow.UpdateMethod
import io.temporal.workflow.UpdateValidatorMethod
import io.temporal.workflow.Workflow
import io.temporal.workflow.WorkflowInterface
import io.temporal.workflow.WorkflowMethod
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension

/**
 * Spike: proves the embedded Temporal TestServer supports Workflow Update
 * (@UpdateMethod + @UpdateValidatorMethod), synchronous typed invocation with an
 * updateId, validator rejection surfacing, and isEveryHandlerFinished — the load-bearing
 * primitives for the driver lifecycle rewrite. If this passes, the plan's signal+poll-ack
 * fallback is unnecessary.
 */
class UpdateSpikeTest {
  @WorkflowInterface
  interface SpikeWorkflow {
    @WorkflowMethod fun run(): Int

    @UpdateMethod fun add(n: Int): Int

    @UpdateValidatorMethod(updateName = "add")
    fun validateAdd(n: Int)

    @QueryMethod fun total(): Int

    @UpdateMethod fun stop()
  }

  class SpikeWorkflowImpl : SpikeWorkflow {
    private var sum = 0
    private var stopped = false

    override fun run(): Int {
      // Stay alive until stop() is accepted AND all update handlers have drained.
      Workflow.await { stopped && Workflow.isEveryHandlerFinished() }
      return sum
    }

    override fun validateAdd(n: Int) {
      if (n < 0) throw IllegalArgumentException("negative not allowed")
      if (stopped) throw IllegalStateException("already stopped")
    }

    override fun add(n: Int): Int {
      sum += n
      return sum
    }

    override fun total(): Int = sum

    override fun stop() {
      stopped = true
    }
  }

  @RegisterExtension
  val ext: TestWorkflowExtension = TestWorkflowExtension.newBuilder()
    .registerWorkflowImplementationTypes(SpikeWorkflowImpl::class.java)
    .setDoNotStart(true)
    .build()

  @Test
  fun `test server accepts synchronous updates with updateId and validator`(
    testEnv: TestWorkflowEnvironment,
    worker: Worker,
    workflow: SpikeWorkflow,
  ) {
    testEnv.start()
    val client = testEnv.workflowClient
    WorkflowClient.start(workflow::run)

    // Synchronous typed update returns the handler's result.
    val r1 = workflow.add(3)
    assertEquals(3, r1)
    val r2 = workflow.add(4)
    assertEquals(7, r2)
    assertEquals(7, workflow.total())

    // Idempotent update via updateId: same id must not double-apply on the same run.
    val stub = WorkflowStub.fromTyped(workflow)
    val opts = UpdateOptions.newBuilder(Integer::class.java)
      .setUpdateName("add")
      .setUpdateId("dedupe-key-1")
      .setWaitForStage(WorkflowUpdateStage.COMPLETED)
      .build()
    val first = stub.startUpdate(opts, 5).resultAsync.get() as Int
    val second = stub.startUpdate(opts, 5).resultAsync.get() as Int
    assertEquals(first, second, "same updateId must return the cached result, not double-apply")
    assertEquals(12, workflow.total(), "updateId dedupe: 5 applied once => 7+5=12")

    // Validator rejection surfaces as WorkflowUpdateException (round-trip through the server).
    val ex = assertThrows(WorkflowUpdateException::class.java) { workflow.add(-1) }
    assertTrue(
      generateSequence(ex as Throwable) { it.cause }.any { it.message?.contains("negative") == true },
      "validator message should propagate, got: $ex",
    )
    assertEquals(12, workflow.total(), "rejected update must not mutate state")

    // stop() lets run() observe isEveryHandlerFinished and complete.
    workflow.stop()
    val result = stub.getResult(Integer::class.java) as Int
    assertEquals(12, result)
  }
}
