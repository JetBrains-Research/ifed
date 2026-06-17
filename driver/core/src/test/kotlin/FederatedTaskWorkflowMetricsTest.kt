package org.jetbrains.ifed.driver.core

import io.temporal.testing.TestWorkflowEnvironment
import io.temporal.testing.TestWorkflowExtension
import io.temporal.worker.Worker
import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.assigner.api.http.AgentProposal
import org.jetbrains.ifed.assigner.api.http.AgentProposalUpload
import org.jetbrains.ifed.assigner.api.http.AgentSubmission
import org.jetbrains.ifed.assigner.api.http.AgentTask
import org.jetbrains.ifed.assigner.api.http.IterationErrorStats
import org.jetbrains.ifed.common.types.AssignSeparationPolicy
import org.jetbrains.ifed.common.types.ComputationPolicy
import org.jetbrains.ifed.common.types.Requirements
import org.jetbrains.ifed.driver.api.http.FederatedIterationResult
import org.jetbrains.ifed.driver.api.temporal.FederatedIterationWorkflow
import org.jetbrains.ifed.driver.api.temporal.FederatedTaskWorkflow
import org.jetbrains.ifed.driver.api.temporal.WorkflowIteration
import org.jetbrains.ifed.driver.api.temporal.WorkflowTask
import org.jetbrains.ifed.engine.api.common.ComputationEngine
import org.jetbrains.ifed.population.Population
import org.jetbrains.ifed.population.VersionRange
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension
import java.nio.file.Path
import java.time.Duration

class FederatedTaskWorkflowMetricsTest {

  @RegisterExtension
  val testWorkflowExtension: TestWorkflowExtension = TestWorkflowExtension.newBuilder()
    .registerWorkflowImplementationTypes(FederatedTaskWorkflowImpl::class.java)
    .setDoNotStart(true)
    .build()

  private fun makeTask(iterationCount: Long) = WorkflowTask(
    population = Population(name = "", cardinality = 0, version = VersionRange.of("0.0.0")),
    engine = ComputationEngine(),
    workDir = "/tmp/federated",
    serverPlan = ArtifactReference("", ""),
    agentPlan = ArtifactReference("agent_plan.pb", "checksum"),
    sourceState = ArtifactReference("src", ""),
    policy = ComputationPolicy(emptyList(), AssignSeparationPolicy(0), Requirements()),
    iterationCount = iterationCount,
    storage = ArtifactStorageSpec.Fs(rootDir = Path.of("")),
    accessTtl = Duration.ofMinutes(10),
  )

  private fun registerIterationWithMetrics(
    worker: Worker,
    metricsByIteration: Map<Long, Map<String, Double>>,
  ) {
    worker.registerWorkflowImplementationFactory(FederatedIterationWorkflow::class.java) {
      object : FederatedIterationWorkflow {
        override fun execute(iteration: WorkflowIteration): FederatedIterationResult =
          FederatedIterationResult(
            ArtifactReference(iteration.targetState, "chk"),
            metrics = metricsByIteration[iteration.iterationNumber] ?: emptyMap(),
          )
        override fun propose(proposal: AgentProposal) {}
        override fun submit(submission: AgentSubmission) {}
        override fun abort(abort: org.jetbrains.ifed.assigner.api.http.AgentAbort) {}
        override fun agentTask(): AgentTask = error("not used")
        override fun getApproval(agentId: String): AgentProposalUpload = error("not used")
        override fun getAbortStats(): IterationErrorStats = error("not used")
      }
    }
  }

  // ── after N iterations getMetrics returns sorted perIteration ─────────────

  @Test
  fun `getMetrics returns per-iteration metrics sorted by iteration number`(
    testEnv: TestWorkflowEnvironment,
    worker: Worker,
    workflow: FederatedTaskWorkflow,
  ) = runTest {
    registerIterationWithMetrics(
      worker,
      mapOf(
        1L to mapOf("loss" to 0.9),
        2L to mapOf("loss" to 0.7),
      ),
    )
    testEnv.start()
    workflow.execute(makeTask(iterationCount = 2L))

    val tm = workflow.getMetrics()
    assertEquals(2, tm.perIteration.size)
    assertEquals(1L, tm.perIteration[0].iteration)
    assertEquals(2L, tm.perIteration[1].iteration)
  }

  @Test
  fun `getMetrics metrics map contains the values returned by iteration workflow`(
    testEnv: TestWorkflowEnvironment,
    worker: Worker,
    workflow: FederatedTaskWorkflow,
  ) = runTest {
    registerIterationWithMetrics(
      worker,
      mapOf(1L to mapOf("loss" to 0.42, "acc" to 0.85)),
    )
    testEnv.start()
    workflow.execute(makeTask(iterationCount = 1L))

    val tm = workflow.getMetrics()
    val it1 = tm.perIteration[0]
    assertEquals(0.42, it1.metrics["loss"])
    assertEquals(0.85, it1.metrics["acc"])
  }

  @Test
  fun `getMetrics returns empty perIteration when no iterations emit metrics`(
    testEnv: TestWorkflowEnvironment,
    worker: Worker,
    workflow: FederatedTaskWorkflow,
  ) = runTest {
    registerIterationWithMetrics(worker, mapOf(1L to emptyMap()))
    testEnv.start()
    workflow.execute(makeTask(iterationCount = 1L))

    val tm = workflow.getMetrics()
    assertEquals(1, tm.perIteration.size)
    assertTrue(tm.perIteration[0].metrics.isEmpty())
  }
}
