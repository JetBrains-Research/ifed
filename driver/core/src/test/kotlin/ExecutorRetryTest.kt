package org.jetbrains.ifed.driver.core

import io.mockk.every
import io.temporal.activity.Activity
import io.temporal.api.enums.v1.IndexedValueType
import io.temporal.client.WorkflowClient
import io.temporal.client.WorkflowStub
import io.temporal.failure.ApplicationFailure
import io.temporal.testing.TestWorkflowEnvironment
import io.temporal.testing.TestWorkflowExtension
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.assigner.api.http.AgentProposal
import org.jetbrains.ifed.assigner.api.http.AgentSubmission
import org.jetbrains.ifed.common.types.AssignSeparationPolicy
import org.jetbrains.ifed.common.types.ComputationPolicy
import org.jetbrains.ifed.common.types.Requirements
import org.jetbrains.ifed.driver.api.http.FederatedIterationResult
import org.jetbrains.ifed.driver.api.temporal.*
import org.jetbrains.ifed.engine.api.common.ComputationEngine
import org.jetbrains.ifed.engine.api.common.ExecutionEngineType
import org.jetbrains.ifed.executor.api.AggregationArgs
import org.jetbrains.ifed.executor.api.AggregationResult
import org.jetbrains.ifed.executor.api.Constants.Companion.EXECUTION_TASK_QUEUE
import org.jetbrains.ifed.population.Population
import org.jetbrains.ifed.population.VersionRange
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.extension.RegisterExtension
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit

// Exercises the real executor() RetryOptions from Executor.kt via the FederatedIterationWorkflowImpl aggregate() call.
class ExecutorRetryTest {
  @RegisterExtension
  val testWorkflowExtension: TestWorkflowExtension = TestWorkflowExtension.newBuilder()
    .registerSearchAttribute(Constants.SA_ASSIGNABLE, IndexedValueType.INDEXED_VALUE_TYPE_BOOL)
    .registerSearchAttribute(Constants.SA_POPULATION, IndexedValueType.INDEXED_VALUE_TYPE_TEXT)
    .registerWorkflowImplementationTypes(FederatedIterationWorkflowImpl::class.java)
    .setDoNotStart(true)
    .build()

  private fun isAssignable(workflow: FederatedIterationWorkflow): Boolean =
    WorkflowStub.fromTyped(workflow).describe().typedSearchAttributes.get(SearchAttrs.ASSIGNABLE) == true

  private suspend fun waitUntilAssignable(workflow: FederatedIterationWorkflow) {
    while (!isAssignable(workflow)) {
      delay(100)
    }
  }

  private fun makeIteration() = WorkflowIteration(
    taskId = "task",
    iterationNumber = 0,
    population = Population(name = "pop", cardinality = 1, version = VersionRange.of("0.0.0")),
    storage = ArtifactStorageSpec.Fs(rootDir = Path.of("")),
    computation = WorkflowComputation(
      engine = ComputationEngine(type = ExecutionEngineType.KOTLIN),
      workDir = "work",
      serverPlan = ArtifactReference("plan.pb", ""),
      agentPlan = ArtifactReference("work/agent_plan.pb", "checksum"),
      sourceState = ArtifactReference("", ""),
      policy = ComputationPolicy(emptyList(), AssignSeparationPolicy(0), Requirements()),
    ),
    targetState = "target/cp",
    accessTtl = Duration.ofMinutes(10),
    metrics = null,
  )

  private suspend fun runToCompletion(
    workflow: FederatedIterationWorkflow,
  ): CompletableFuture<FederatedIterationResult> {
    val resultFuture = WorkflowClient.execute<FederatedIterationResult> { workflow.execute(makeIteration()) }
    waitUntilAssignable(workflow)
    workflow.propose(AgentProposal("a1", "", 100))
    workflow.submit(AgentSubmission("a1", "", ""))
    return resultFuture
  }

  @Test
  fun lostAggregationIsRetriedWithinFortySeconds(
    workflow: FederatedIterationWorkflow,
    testEnv: TestWorkflowEnvironment,
  ) = runTest {
    val executorMock = mockExecutionActivity()
    var attempts = 0
    var lostAt = 0L
    var retriedAt = 0L
    every { executorMock.aggregate(any()) } answers {
      attempts++
      if (attempts == 1) {
        lostAt = testEnv.currentTimeMillis()
        Activity.getExecutionContext().doNotCompleteOnReturn()
      } else {
        retriedAt = testEnv.currentTimeMillis()
      }
      AggregationResult(ArtifactReference(firstArg<AggregationArgs>().aggrState, "some"))
    }
    testEnv.newWorker(EXECUTION_TASK_QUEUE).registerActivitiesImplementations(executorMock)
    testEnv.start()

    val result = runToCompletion(workflow).get(40, TimeUnit.SECONDS)

    assertEquals("target/cp", result.targetState.path)
    assertEquals(2, attempts)
    assertTrue(retriedAt - lostAt <= 40_000, "Lost aggregation recovery took ${retriedAt - lostAt} ms")
  }

  @Test
  fun transientActivityFailureIsRetriedAndIterationSucceeds(
    workflow: FederatedIterationWorkflow,
    testEnv: TestWorkflowEnvironment,
  ) = runTest {
    val worker = testEnv.newWorker(EXECUTION_TASK_QUEUE)
    val executorMock = mockExecutionActivity()
    var attempts = 0
    every { executorMock.aggregate(any()) } answers {
      attempts++
      if (attempts == 1) throw RuntimeException("Worker execution timed out after PT10M")
      AggregationResult(ArtifactReference(firstArg<AggregationArgs>().aggrState, "some"))
    }
    worker.registerActivitiesImplementations(executorMock)
    testEnv.start()

    val result = runToCompletion(workflow).get()

    assertEquals(2, attempts)
    assertEquals("target/cp", result.targetState.path)
  }

  @Test
  fun permanentActivityFailureIsNotRetried(
    workflow: FederatedIterationWorkflow,
    testEnv: TestWorkflowEnvironment,
  ) = runTest {
    val worker = testEnv.newWorker(EXECUTION_TASK_QUEUE)
    val executorMock = mockExecutionActivity()
    var attempts = 0
    every { executorMock.aggregate(any()) } answers {
      attempts++
      throw ApplicationFailure.newNonRetryableFailure("plan bug: ValueError", "PlanBug")
    }
    worker.registerActivitiesImplementations(executorMock)
    testEnv.start()

    val resultFuture = runToCompletion(workflow)

    assertThrows<ExecutionException> { resultFuture.get() }
    assertEquals(1, attempts)
  }

  @Test
  fun activityRetriesExhaustAtConfiguredMaximum(
    workflow: FederatedIterationWorkflow,
    testEnv: TestWorkflowEnvironment,
  ) = runTest {
    val worker = testEnv.newWorker(EXECUTION_TASK_QUEUE)
    val executorMock = mockExecutionActivity()
    var attempts = 0
    every { executorMock.aggregate(any()) } answers {
      attempts++
      throw RuntimeException("Worker execution timed out after PT10M")
    }
    worker.registerActivitiesImplementations(executorMock)
    testEnv.start()

    val resultFuture = runToCompletion(workflow)

    assertThrows<ExecutionException> { resultFuture.get() }
    assertEquals(10, attempts)
  }
}
