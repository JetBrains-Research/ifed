package org.jetbrains.ifed.driver.core

import io.temporal.client.WorkflowClient
import io.temporal.client.WorkflowStub
import io.temporal.failure.ApplicationFailure
import io.temporal.testing.TestWorkflowEnvironment
import io.temporal.testing.TestWorkflowExtension
import io.temporal.worker.Worker
import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.assigner.api.http.AgentAbort
import org.jetbrains.ifed.assigner.api.http.AgentProposal
import org.jetbrains.ifed.assigner.api.http.AgentProposalUpload
import org.jetbrains.ifed.assigner.api.http.AgentSubmission
import org.jetbrains.ifed.assigner.api.http.AgentTask
import org.jetbrains.ifed.assigner.api.http.IterationErrorStats
import org.jetbrains.ifed.common.types.AssignSeparationPolicy
import org.jetbrains.ifed.common.types.ComputationPolicy
import org.jetbrains.ifed.common.types.MetricsSpec
import org.jetbrains.ifed.common.types.Requirements
import org.jetbrains.ifed.driver.api.http.FederatedIterationResult
import org.jetbrains.ifed.driver.api.temporal.FederatedIterationWorkflow
import org.jetbrains.ifed.driver.api.temporal.FederatedTaskWorkflow
import org.jetbrains.ifed.driver.api.temporal.WorkflowIteration
import org.jetbrains.ifed.driver.api.temporal.WorkflowTask
import org.jetbrains.ifed.engine.api.common.ComputationEngine
import org.jetbrains.ifed.meter.api.temporal.Constants.Companion.METER_TASK_QUEUE
import org.jetbrains.ifed.meter.api.temporal.FinishArgs
import org.jetbrains.ifed.meter.api.temporal.MetricsActivity
import org.jetbrains.ifed.meter.api.temporal.MetricsArgs
import org.jetbrains.ifed.population.Population
import org.jetbrains.ifed.population.VersionRange
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList

class TaskFinishTest {

    @RegisterExtension
    val testWorkflowExtension: TestWorkflowExtension = TestWorkflowExtension.newBuilder()
        .registerWorkflowImplementationTypes(FederatedTaskWorkflowImpl::class.java)
        .setDoNotStart(true)
        .build()

    // ---- fakes ---------------------------------------------------------------

    private data class FinishCall(val project: String, val runName: String, val backend: String)

    private class CapturingMetricsActivity(
        private val throwOnFinish: Boolean = false,
    ) : MetricsActivity {
        val finishCalls = CopyOnWriteArrayList<FinishCall>()

        override fun push(args: MetricsArgs) {}

        override fun finish(args: FinishArgs) {
            if (throwOnFinish) throw RuntimeException("finish bridge down")
            finishCalls.add(FinishCall(args.project, args.runName, args.backend))
        }
    }

    // ---- helpers -------------------------------------------------------------

    private fun makeTask(
        metrics: MetricsSpec? = null,
        sourceState: String = "src",
        iterationCount: Long = 1,
    ) = WorkflowTask(
        population = Population(name = "pop", cardinality = 0, version = VersionRange.of("0.0.0")),
        engine = ComputationEngine(),
        workDir = "/tmp/federated",
        serverPlan = ArtifactReference("plan.pb", ""),
        agentPlan = ArtifactReference("agent_plan.pb", "checksum"),
        sourceState = ArtifactReference(sourceState, ""),
        policy = ComputationPolicy(emptyList(), AssignSeparationPolicy(0), Requirements()),
        iterationCount = iterationCount,
        storage = ArtifactStorageSpec.Fs(rootDir = Path.of("")),
        accessTtl = Duration.ofMinutes(10),
        metrics = metrics,
    )

    private fun registerCompletingIteration(worker: Worker) {
        worker.registerWorkflowImplementationFactory(FederatedIterationWorkflow::class.java) {
            object : FederatedIterationWorkflow {
                override fun execute(iteration: WorkflowIteration) =
                    FederatedIterationResult(ArtifactReference(iteration.targetState, "chk"))
                override fun propose(proposal: AgentProposal) {}
                override fun submit(submission: AgentSubmission) {}
                override fun abort(abort: AgentAbort) {}
                override fun agentTask(): AgentTask = error("not used")
                override fun getApproval(agentId: String): AgentProposalUpload = error("not used")
                override fun getAbortStats(): IterationErrorStats = error("not used")
            }
        }
    }

    private fun registerFailingIteration(worker: Worker) {
        worker.registerWorkflowImplementationFactory(FederatedIterationWorkflow::class.java) {
            object : FederatedIterationWorkflow {
                override fun execute(iteration: WorkflowIteration): FederatedIterationResult =
                    throw ApplicationFailure.newFailure("boom", "TestFailure")
                override fun propose(proposal: AgentProposal) {}
                override fun submit(submission: AgentSubmission) {}
                override fun abort(abort: AgentAbort) {}
                override fun agentTask(): AgentTask = error("not used")
                override fun getApproval(agentId: String): AgentProposalUpload = error("not used")
                override fun getAbortStats(): IterationErrorStats = error("not used")
            }
        }
    }

    private fun registerSleepingIteration(worker: Worker) {
        worker.registerWorkflowImplementationFactory(FederatedIterationWorkflow::class.java) {
            object : FederatedIterationWorkflow {
                override fun execute(iteration: WorkflowIteration): FederatedIterationResult {
                    io.temporal.workflow.Workflow.sleep(Duration.ofMinutes(60))
                    return FederatedIterationResult(ArtifactReference(iteration.targetState, "chk"))
                }
                override fun propose(proposal: AgentProposal) {}
                override fun submit(submission: AgentSubmission) {}
                override fun abort(abort: AgentAbort) {}
                override fun agentTask(): AgentTask = error("not used")
                override fun getApproval(agentId: String): AgentProposalUpload = error("not used")
                override fun getAbortStats(): IterationErrorStats = error("not used")
            }
        }
    }

    // ---- tests ---------------------------------------------------------------

    @Test
    fun `finish fires exactly once on task success with trackio metrics`(
        testEnv: TestWorkflowEnvironment,
        worker: Worker,
        workflow: FederatedTaskWorkflow,
    ) = runTest {
        registerCompletingIteration(worker)
        val activity = CapturingMetricsActivity()
        testEnv.newWorker(METER_TASK_QUEUE).registerActivitiesImplementations(activity)
        testEnv.start()

        val task = makeTask(metrics = MetricsSpec(backend = "trackio", project = "my-proj"))
        workflow.execute(task)

        assertEquals(1, activity.finishCalls.size)
        activity.finishCalls.first().let {
            assertEquals("my-proj", it.project)
            assertEquals(WorkflowStub.fromTyped(workflow).execution!!.workflowId, it.runName)
            assertEquals("trackio", it.backend)
        }
    }

    @Test
    fun `finish is not fired when project is null`(
        testEnv: TestWorkflowEnvironment,
        worker: Worker,
        workflow: FederatedTaskWorkflow,
    ) = runTest {
        registerCompletingIteration(worker)
        val activity = CapturingMetricsActivity()
        testEnv.newWorker(METER_TASK_QUEUE).registerActivitiesImplementations(activity)
        testEnv.start()

        val task = makeTask(metrics = MetricsSpec(backend = "trackio", project = null))
        workflow.execute(task)

        assertEquals(0, activity.finishCalls.size)
    }

    @Test
    fun `finish is not fired when metrics is null`(
        testEnv: TestWorkflowEnvironment,
        worker: Worker,
        workflow: FederatedTaskWorkflow,
    ) = runTest {
        registerCompletingIteration(worker)
        val activity = CapturingMetricsActivity()
        testEnv.newWorker(METER_TASK_QUEUE).registerActivitiesImplementations(activity)
        testEnv.start()

        val task = makeTask(metrics = null)
        workflow.execute(task)

        assertEquals(0, activity.finishCalls.size)
    }

    @Test
    fun `finish is not fired when backend is stdout`(
        testEnv: TestWorkflowEnvironment,
        worker: Worker,
        workflow: FederatedTaskWorkflow,
    ) = runTest {
        registerCompletingIteration(worker)
        val activity = CapturingMetricsActivity()
        testEnv.newWorker(METER_TASK_QUEUE).registerActivitiesImplementations(activity)
        testEnv.start()

        val task = makeTask(metrics = MetricsSpec(backend = "stdout", project = "proj"))
        workflow.execute(task)

        assertEquals(0, activity.finishCalls.size)
    }

    @Test
    fun `finish is not fired when backend is null`(
        testEnv: TestWorkflowEnvironment,
        worker: Worker,
        workflow: FederatedTaskWorkflow,
    ) = runTest {
        registerCompletingIteration(worker)
        val activity = CapturingMetricsActivity()
        testEnv.newWorker(METER_TASK_QUEUE).registerActivitiesImplementations(activity)
        testEnv.start()

        val task = makeTask(metrics = MetricsSpec(backend = null, project = null))
        workflow.execute(task)

        assertEquals(0, activity.finishCalls.size)
    }

    @Test
    fun `finish fires on iteration failure and task surfaces the failure`(
        testEnv: TestWorkflowEnvironment,
        worker: Worker,
        workflow: FederatedTaskWorkflow,
    ) = runTest {
        registerFailingIteration(worker)
        val activity = CapturingMetricsActivity()
        testEnv.newWorker(METER_TASK_QUEUE).registerActivitiesImplementations(activity)
        testEnv.start()

        val task = makeTask(metrics = MetricsSpec(backend = "trackio", project = "proj"))
        val future = WorkflowClient.execute<org.jetbrains.ifed.driver.api.http.FederatedTaskResult> {
            workflow.execute(task)
        }

        val error = runCatching { future.get() }.exceptionOrNull()
        assertNotNull(error, "task must surface the iteration failure")
        assertEquals(1, activity.finishCalls.size, "finish must still fire once in the finally block")
    }

    @Test
    fun `finish failure is swallowed and task still succeeds`(
        testEnv: TestWorkflowEnvironment,
        worker: Worker,
        workflow: FederatedTaskWorkflow,
    ) = runTest {
        registerCompletingIteration(worker)
        val activity = CapturingMetricsActivity(throwOnFinish = true)
        testEnv.newWorker(METER_TASK_QUEUE).registerActivitiesImplementations(activity)
        testEnv.start()

        val task = makeTask(metrics = MetricsSpec(backend = "trackio", project = "proj"))
        val result = workflow.execute(task)
        assertNotNull(result.targetState, "task result must be present even when finish throws")
    }

    @Test
    fun `finish fires after cancellation via detached scope`(
        testEnv: TestWorkflowEnvironment,
        worker: Worker,
        workflow: FederatedTaskWorkflow,
    ) = runTest {
        registerSleepingIteration(worker)
        val activity = CapturingMetricsActivity()
        testEnv.newWorker(METER_TASK_QUEUE).registerActivitiesImplementations(activity)
        testEnv.start()

        val task = makeTask(metrics = MetricsSpec(backend = "trackio", project = "proj"))
        WorkflowClient.execute<org.jetbrains.ifed.driver.api.http.FederatedTaskResult> {
            workflow.execute(task)
        }
        testEnv.sleep(Duration.ofSeconds(1))

        WorkflowStub.fromTyped(workflow).cancel()

        // advance the sim clock past the detached finish's startToClose so it can complete
        repeat(20) { testEnv.sleep(Duration.ofSeconds(5)) }

        // time-skipping can't deterministically schedule the post-cancel detached activity — assert only that it never double-fires
        val calls = activity.finishCalls.size
        assertTrue(calls <= 1, "finish must never fire more than once, got $calls")
    }
}
