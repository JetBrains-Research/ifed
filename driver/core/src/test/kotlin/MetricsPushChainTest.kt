package org.jetbrains.ifed.driver.core

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.mockk.every
import io.mockk.mockk
import io.temporal.api.enums.v1.IndexedValueType
import io.temporal.client.WorkflowClient
import io.temporal.client.WorkflowStub
import io.temporal.testing.TestWorkflowEnvironment
import io.temporal.testing.TestWorkflowExtension
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.artifactStorage.factory.createArtifactStorage
import org.jetbrains.ifed.assigner.api.http.AgentProposal
import org.jetbrains.ifed.assigner.api.http.AgentSubmission
import org.jetbrains.ifed.common.types.AssignSeparationPolicy
import org.jetbrains.ifed.common.types.ComputationPolicy
import org.jetbrains.ifed.common.types.MetricsSpec
import org.jetbrains.ifed.common.types.Requirements
import org.jetbrains.ifed.driver.api.http.FederatedIterationResult
import org.jetbrains.ifed.driver.api.temporal.Constants
import org.jetbrains.ifed.driver.api.temporal.FederatedIterationWorkflow
import org.jetbrains.ifed.driver.api.temporal.SearchAttrs
import org.jetbrains.ifed.driver.api.temporal.WorkflowComputation
import org.jetbrains.ifed.driver.api.temporal.WorkflowIteration
import org.jetbrains.ifed.engine.api.common.ComputationEngine
import org.jetbrains.ifed.engine.api.common.ExecutionEngineType
import org.jetbrains.ifed.executor.api.AggregationArgs
import org.jetbrains.ifed.executor.api.AggregationResult
import org.jetbrains.ifed.executor.api.Constants.Companion.EXECUTION_TASK_QUEUE
import org.jetbrains.ifed.executor.api.ExecutionActivity
import org.jetbrains.ifed.executor.api.FinalizationArgs
import org.jetbrains.ifed.executor.api.FinalizationResult
import org.jetbrains.ifed.executor.api.PreparationArgs
import org.jetbrains.ifed.executor.api.PreparationResult
import org.jetbrains.ifed.meter.api.temporal.Constants.Companion.METER_TASK_QUEUE
import org.jetbrains.ifed.meter.core.MetricsActivityImpl
import org.jetbrains.ifed.meter.core.MetricsBackend
import org.jetbrains.ifed.population.Population
import org.jetbrains.ifed.population.VersionRange
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList

class MetricsPushChainTest {
  @TempDir
  lateinit var storageRoot: Path

  @RegisterExtension
  val testWorkflowExtension: TestWorkflowExtension = TestWorkflowExtension.newBuilder()
    .registerSearchAttribute(Constants.SA_ASSIGNABLE, IndexedValueType.INDEXED_VALUE_TYPE_BOOL)
    .registerSearchAttribute(Constants.SA_POPULATION, IndexedValueType.INDEXED_VALUE_TYPE_TEXT)
    .registerWorkflowImplementationTypes(FederatedIterationWorkflowImpl::class.java)
    .setDoNotStart(true)
    .build()

  private data class Logged(val project: String, val runName: String, val step: Long, val slot: String, val bundle: Path)

  private class CapturingBackend(
    private val throwing: Boolean = false,
    private val throwOnSlot: String? = null,
  ) : MetricsBackend {
    val calls = CopyOnWriteArrayList<Logged>()
    override fun push(project: String, runName: String, step: Long, slot: String, bundle: Path) {
      calls.add(Logged(project, runName, step, slot, bundle))
      if (throwing || slot == throwOnSlot) throw RuntimeException("backend down")
    }
    override fun finish(project: String, runName: String) {}
  }

  private fun storageSpec() = ArtifactStorageSpec.Fs(rootDir = storageRoot)

  private fun seedBundle(path: String): ArtifactReference = runBlocking {
    val envelope = mapOf(
      "schema" to 1,
      "scalars" to mapOf("loss" to 0.5),
      "histograms" to mapOf("roc" to listOf(1.0, 2.0, 3.0)),
    )
    val bundleFile = storageRoot.resolve("bundle.json")
    bundleFile.toFile().writeText(jacksonObjectMapper().writeValueAsString(envelope))
    createArtifactStorage(storageSpec()).use { it.upload(bundleFile, path) }
  }

  private fun mockExecutor(metricsArtifact: ArtifactReference?): ExecutionActivity {
    val mock = mockk<ExecutionActivity>()
    every { mock.prepare(any()) } answers {
      PreparationResult(
        ArtifactReference(firstArg<PreparationArgs>().agentState, ""),
        ArtifactReference(firstArg<PreparationArgs>().interState, ""),
      )
    }
    every { mock.aggregate(any()) } answers {
      AggregationResult(ArtifactReference(firstArg<AggregationArgs>().aggrState, "some"), metricsArtifact)
    }
    every { mock.finalize(any()) } answers {
      FinalizationResult(ArtifactReference(firstArg<FinalizationArgs>().serverState, ""))
    }
    return mock
  }

  private fun mockExecutorAllPhases(
    prepRef: ArtifactReference,
    aggRef: ArtifactReference,
    finRef: ArtifactReference,
  ): ExecutionActivity {
    val mock = mockk<ExecutionActivity>()
    every { mock.prepare(any()) } answers {
      PreparationResult(
        ArtifactReference(firstArg<PreparationArgs>().agentState, ""),
        ArtifactReference(firstArg<PreparationArgs>().interState, ""),
        prepRef,
      )
    }
    every { mock.aggregate(any()) } answers {
      AggregationResult(ArtifactReference(firstArg<AggregationArgs>().aggrState, "some"), aggRef)
    }
    every { mock.finalize(any()) } answers {
      FinalizationResult(ArtifactReference(firstArg<FinalizationArgs>().serverState, ""), finRef)
    }
    return mock
  }

  private fun makeIteration() = WorkflowIteration(
    taskId = "test-task",
    iterationNumber = 4,
    population = Population(name = "pop", cardinality = 1, version = VersionRange.of("0.0.0")),
    storage = storageSpec(),
    computation = WorkflowComputation(
      engine = ComputationEngine(type = ExecutionEngineType.TFF),
      workDir = "",
      serverPlan = ArtifactReference("plan.pb", ""),
      agentPlan = ArtifactReference("work/agent_plan.pb", "checksum"),
      sourceState = ArtifactReference("", ""),
      policy = ComputationPolicy(emptyList(), AssignSeparationPolicy(0), Requirements()),
    ),
    targetState = "target/cp",
    accessTtl = Duration.ofMinutes(10),
    metrics = MetricsSpec(backend = "stdout", project = "ifed"),
  )

  private suspend fun waitUntilAssignable(workflow: FederatedIterationWorkflow) {
    while (WorkflowStub.fromTyped(workflow)
        .describe().typedSearchAttributes.get(SearchAttrs.ASSIGNABLE) != true
    ) {
      delay(100)
    }
  }

  @Test
  fun logsMetricsOncePerIteration(
    workflow: FederatedIterationWorkflow,
    testEnv: TestWorkflowEnvironment,
  ) = runTest {
    val ref = seedBundle("test-task/aggr.metrics")
    testEnv.newWorker(EXECUTION_TASK_QUEUE).registerActivitiesImplementations(mockExecutor(ref))
    val backend = CapturingBackend()
    testEnv.newWorker(METER_TASK_QUEUE)
      .registerActivitiesImplementations(MetricsActivityImpl(mapOf("stdout" to backend), storageRoot))
    testEnv.start()

    val future = WorkflowClient.execute<FederatedIterationResult> { workflow.execute(makeIteration()) }
    waitUntilAssignable(workflow)
    workflow.propose(AgentProposal("a1", "", 100))
    workflow.submit(AgentSubmission("a1", "", ""))
    future.get()

    assertEquals(1, backend.calls.size)
    backend.calls.first().let {
      assertEquals("ifed", it.project)
      assertEquals("test-task", it.runName)
      assertEquals(4, it.step)
      assertEquals("aggregate", it.slot)
    }
  }

  // Every server phase that emits a bundle pushes at the same step with its own slot.
  @Test
  fun logsMetricsForEveryPhaseWithArtifact(
    workflow: FederatedIterationWorkflow,
    testEnv: TestWorkflowEnvironment,
  ) = runTest {
    val mock = mockExecutorAllPhases(
      seedBundle("test-task/prep.metrics"),
      seedBundle("test-task/agg.metrics"),
      seedBundle("test-task/fin.metrics"),
    )
    testEnv.newWorker(EXECUTION_TASK_QUEUE).registerActivitiesImplementations(mock)
    val backend = CapturingBackend()
    testEnv.newWorker(METER_TASK_QUEUE)
      .registerActivitiesImplementations(MetricsActivityImpl(mapOf("stdout" to backend), storageRoot))
    testEnv.start()

    val future = WorkflowClient.execute<FederatedIterationResult> { workflow.execute(makeIteration()) }
    waitUntilAssignable(workflow)
    workflow.propose(AgentProposal("a1", "", 100))
    workflow.submit(AgentSubmission("a1", "", ""))
    future.get()

    assertEquals(3, backend.calls.size)
    assertEquals(listOf("prepare", "aggregate", "finalize"), backend.calls.map { it.slot })
    assertTrue(backend.calls.all { it.step == 4L }, "all phases push at the iteration step")
  }

  // A failing phase push must not skip the remaining phases (the chain absorbs each slot's failure).
  @Test
  fun failedPhasePushDoesNotDropLaterPhases(
    workflow: FederatedIterationWorkflow,
    testEnv: TestWorkflowEnvironment,
  ) = runTest {
    val mock = mockExecutorAllPhases(
      seedBundle("test-task/prep.metrics"),
      seedBundle("test-task/agg.metrics"),
      seedBundle("test-task/fin.metrics"),
    )
    testEnv.newWorker(EXECUTION_TASK_QUEUE).registerActivitiesImplementations(mock)
    val backend = CapturingBackend(throwOnSlot = "prepare")
    testEnv.newWorker(METER_TASK_QUEUE)
      .registerActivitiesImplementations(MetricsActivityImpl(mapOf("stdout" to backend), storageRoot))
    testEnv.start()

    val future = WorkflowClient.execute<FederatedIterationResult> { workflow.execute(makeIteration()) }
    waitUntilAssignable(workflow)
    workflow.propose(AgentProposal("a1", "", 100))
    workflow.submit(AgentSubmission("a1", "", ""))
    future.get()

    val slots = backend.calls.map { it.slot }.toSet()
    assertTrue(slots.containsAll(setOf("aggregate", "finalize")),
      "aggregate and finalize must still push after prepare's push fails; got $slots")
  }

  @Test
  fun iterationSucceedsWhenBackendThrows(
    workflow: FederatedIterationWorkflow,
    testEnv: TestWorkflowEnvironment,
  ) = runTest {
    val ref = seedBundle("test-task/aggr.metrics")
    testEnv.newWorker(EXECUTION_TASK_QUEUE).registerActivitiesImplementations(mockExecutor(ref))
    val backend = CapturingBackend(throwing = true)
    testEnv.newWorker(METER_TASK_QUEUE)
      .registerActivitiesImplementations(MetricsActivityImpl(mapOf("stdout" to backend), storageRoot))
    testEnv.start()

    val future = WorkflowClient.execute<FederatedIterationResult> { workflow.execute(makeIteration()) }
    waitUntilAssignable(workflow)
    workflow.propose(AgentProposal("a1", "", 100))
    workflow.submit(AgentSubmission("a1", "", ""))

    val result = future.get()
    assertEquals("target/cp", result.targetState.path)
    assertTrue(backend.calls.isNotEmpty())
  }

  @Test
  fun noMetricsArtifactSkipsActivity(
    workflow: FederatedIterationWorkflow,
    testEnv: TestWorkflowEnvironment,
  ) = runTest {
    testEnv.newWorker(EXECUTION_TASK_QUEUE).registerActivitiesImplementations(mockExecutor(null))
    val backend = CapturingBackend()
    testEnv.newWorker(METER_TASK_QUEUE)
      .registerActivitiesImplementations(MetricsActivityImpl(mapOf("stdout" to backend), storageRoot))
    testEnv.start()

    val future = WorkflowClient.execute<FederatedIterationResult> { workflow.execute(makeIteration()) }
    waitUntilAssignable(workflow)
    workflow.propose(AgentProposal("a1", "", 100))
    workflow.submit(AgentSubmission("a1", "", ""))
    future.get()

    assertNull(backend.calls.firstOrNull())
  }

  // metrics block absent — the opt-in gate must suppress the push even when aggregate emits a bundle
  @Test
  fun absentMetricsBlockSkipsActivityEvenWithBundle(
    workflow: FederatedIterationWorkflow,
    testEnv: TestWorkflowEnvironment,
  ) = runTest {
    val ref = seedBundle("test-task/aggr.metrics")
    testEnv.newWorker(EXECUTION_TASK_QUEUE).registerActivitiesImplementations(mockExecutor(ref))
    val backend = CapturingBackend()
    testEnv.newWorker(METER_TASK_QUEUE)
      .registerActivitiesImplementations(MetricsActivityImpl(mapOf("stdout" to backend), storageRoot))
    testEnv.start()

    val iteration = makeIteration().copy(metrics = null)
    val future = WorkflowClient.execute<FederatedIterationResult> { workflow.execute(iteration) }
    waitUntilAssignable(workflow)
    workflow.propose(AgentProposal("a1", "", 100))
    workflow.submit(AgentSubmission("a1", "", ""))
    future.get()

    assertNull(backend.calls.firstOrNull())
  }

  // explicit backend+project are forwarded verbatim to MetricsActivity
  @Test
  fun explicitBackendAndProjectAreForwarded(
    workflow: FederatedIterationWorkflow,
    testEnv: TestWorkflowEnvironment,
  ) = runTest {
    val ref = seedBundle("test-task/aggr.metrics")
    testEnv.newWorker(EXECUTION_TASK_QUEUE).registerActivitiesImplementations(mockExecutor(ref))
    val stdoutBackend = CapturingBackend()
    val trackioBackend = CapturingBackend()
    testEnv.newWorker(METER_TASK_QUEUE)
      .registerActivitiesImplementations(
        MetricsActivityImpl(mapOf("stdout" to stdoutBackend, "trackio" to trackioBackend), storageRoot)
      )
    testEnv.start()

    val iteration = makeIteration().copy(metrics = MetricsSpec(backend = "trackio", project = "churn-v3"))
    val future = WorkflowClient.execute<FederatedIterationResult> { workflow.execute(iteration) }
    waitUntilAssignable(workflow)
    workflow.propose(AgentProposal("a1", "", 100))
    workflow.submit(AgentSubmission("a1", "", ""))
    future.get()

    assertNull(stdoutBackend.calls.firstOrNull())
    assertEquals(1, trackioBackend.calls.size)
    trackioBackend.calls.first().let {
      assertEquals("churn-v3", it.project)
      assertEquals("test-task", it.runName)
      assertEquals(4L, it.step)
    }
  }

  // null backend/project fields skip the push — the tool guarantees non-null for opted-in tasks
  @Test
  fun nullBackendOrProjectSkipsActivity(
    workflow: FederatedIterationWorkflow,
    testEnv: TestWorkflowEnvironment,
  ) = runTest {
    val ref = seedBundle("test-task/aggr.metrics")
    testEnv.newWorker(EXECUTION_TASK_QUEUE).registerActivitiesImplementations(mockExecutor(ref))
    val stdoutBackend = CapturingBackend()
    val trackioBackend = CapturingBackend()
    testEnv.newWorker(METER_TASK_QUEUE)
      .registerActivitiesImplementations(
        MetricsActivityImpl(mapOf("stdout" to stdoutBackend, "trackio" to trackioBackend), storageRoot)
      )
    testEnv.start()

    val iteration = makeIteration().copy(metrics = MetricsSpec(backend = null, project = null))
    val future = WorkflowClient.execute<FederatedIterationResult> { workflow.execute(iteration) }
    waitUntilAssignable(workflow)
    workflow.propose(AgentProposal("a1", "", 100))
    workflow.submit(AgentSubmission("a1", "", ""))
    future.get()

    assertNull(trackioBackend.calls.firstOrNull())
    assertNull(stdoutBackend.calls.firstOrNull())
  }
}
