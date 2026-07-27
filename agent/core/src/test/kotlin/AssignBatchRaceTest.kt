package org.jetbrains.ifed.agent.core

import io.mockk.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.assigner.api.http.*
import org.jetbrains.ifed.assigner.client.AssignerClient
import org.jetbrains.ifed.common.types.*
import org.jetbrains.ifed.dataset.api.DatasetStorage
import org.jetbrains.ifed.dataset.api.RetentionPolicy
import org.jetbrains.ifed.engine.api.common.ComputationEngine
import org.jetbrains.ifed.engine.api.common.ExecutionEngineType
import org.jetbrains.ifed.population.Population
import org.jetbrains.ifed.population.Version
import org.jetbrains.ifed.population.VersionRange
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Duration
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

// Regression for Phase 4a: two tasks sharing a separationGroupKey in one assign response must not both pass the guard.
class AssignBatchRaceTest {

    @TempDir
    lateinit var tempDir: Path

    @AfterEach
    fun cleanup() {
        clearAllMocks()
    }

    private fun makeTask(
        taskId: String,
        iterationNumber: Long,
        separationGroupKey: String,
        iterationDelta: Long = 5,
    ): AgentTask = AgentTask(
        taskId = taskId,
        iterationId = "iter-$taskId-$iterationNumber",
        iterationNumber = iterationNumber,
        population = Population(name = "pop", cardinality = 10, version = VersionRange.of("1.0.0")),
        engine = ComputationEngine(type = ExecutionEngineType.KOTLIN),
        policy = ComputationPolicy(
            dataAvailability = emptyList(),
            assignSeparation = AssignSeparationPolicy(
                iterationDelta = iterationDelta,
                separationGroupKey = separationGroupKey,
                separationBaseIndex = 0,
            ),
            require = Requirements(),
        ),
        plan = ArtifactReference(path = "plan", checksum = "plan-cs"),
        state = ArtifactReference(path = "state", checksum = "state-cs"),
        storage = ArtifactStorageSpec.Fs(rootDir = tempDir),
    )

    private fun createRuntime(
        assigner: AssignerClient,
        executor: TaskExecutor,
        history: TaskHistory = mockk(relaxed = true),
        datasets: DatasetStorage = mockk(relaxed = true),
    ): AgentRuntime {
        every { datasets.list() } returns emptyList()
        val ctx = AgentRuntimeContext(
            population = "pop",
            version = Version(1, 0, 0),
            retryDelay = Duration.ofMillis(100),
            datasetRetention = RetentionPolicy(),
            capabilities = Capabilities(
                system = SystemCapabilities(os = "linux", arch = "amd64"),
                hardware = HardwareCapabilities(cpuCount = 2, memoryMb = 512, gpu = false),
                engine = EngineCapabilities(pytorch = false),
            ),
        )
        return AgentRuntime(ctx, assigner, executor, history, datasets, SystemLoadDetectorNoOp())
    }

    // Fails if filterByPolicy goes back to an eager filter over the whole batch.
    @Test
    fun `two tasks with same separationGroupKey in one response result in exactly one accepted`() =
        runTest(timeout = 60.seconds) {
            // Two tasks: same group "shared-grp", iteration 10 and 15 (delta=5, so 10+5>=15 → second skipped).
            val taskA = makeTask("task-A", iterationNumber = 10, separationGroupKey = "shared-grp", iterationDelta = 5)
            val taskB = makeTask("task-B", iterationNumber = 15, separationGroupKey = "shared-grp", iterationDelta = 5)
            val resultPath = java.nio.file.Files.createTempFile("result", ".zip")
            resultPath.toFile().writeText("r")

            val assigner = mockk<AssignerClient>()
            val executor = mockk<TaskExecutor>()
            val history = mockk<TaskHistory>(relaxed = true)

            // history has no prior entry for "shared-grp"
            coEvery { history.hasFailure(any()) } returns false
            coEvery { history.lastIndexForGroup("shared-grp") } returns null

            val roundDone = CompletableDeferred<Unit>()
            var assignCount = 0
            coEvery { assigner.assign(any()) } coAnswers {
                assignCount++
                if (assignCount == 1) AgentAssignment("agent-1", listOf(taskA, taskB))
                else { roundDone.complete(Unit); delay(2000); AgentAssignment("agent-1", emptyList()) }
            }

            coEvery { executor.start() } just Runs
            coEvery { executor.execute(any(), any(), any()) } returns resultPath
            coEvery { assigner.propose(any()) } coAnswers {
                AgentProposalDecision("agent-1", firstArg<AgentProposal>().iterationId, upload = null)
            }

            val runtime = createRuntime(assigner, executor, history)
            runtime.start()
            roundDone.await()
            delay(200) // give coroutines time to settle
            runtime.stop()

            // Exactly one task must have been executed — not both.
            coVerify(exactly = 1) { executor.execute(any(), any(), any()) }
        }

    @Test
    fun `two tasks with different separationGroupKeys in one response are both accepted`() =
        runTest(timeout = 60.seconds) {
            // Different groups: both should pass — no collision.
            val taskA = makeTask("task-A", iterationNumber = 10, separationGroupKey = "group-alpha", iterationDelta = 5)
            val taskB = makeTask("task-B", iterationNumber = 10, separationGroupKey = "group-beta", iterationDelta = 5)
            val resultPath = java.nio.file.Files.createTempFile("result", ".zip")
            resultPath.toFile().writeText("r")

            val assigner = mockk<AssignerClient>()
            val executor = mockk<TaskExecutor>()
            val history = mockk<TaskHistory>(relaxed = true)

            coEvery { history.hasFailure(any()) } returns false
            coEvery { history.lastIndexForGroup(any()) } returns null

            val bothExecuted = CompletableDeferred<Unit>()
            val executedCount = java.util.concurrent.atomic.AtomicInteger()
            val roundDone = CompletableDeferred<Unit>()
            var assignCount = 0
            coEvery { assigner.assign(any()) } coAnswers {
                assignCount++
                if (assignCount == 1) AgentAssignment("agent-1", listOf(taskA, taskB))
                else { roundDone.complete(Unit); delay(2000); AgentAssignment("agent-1", emptyList()) }
            }

            coEvery { executor.start() } just Runs
            coEvery { executor.execute(any(), any(), any()) } coAnswers {
                if (executedCount.incrementAndGet() == 2) bothExecuted.complete(Unit)
                resultPath
            }
            coEvery { assigner.propose(any()) } coAnswers {
                AgentProposalDecision("agent-1", firstArg<AgentProposal>().iterationId, upload = null)
            }

            val runtime = createRuntime(assigner, executor, history)
            runtime.start()
            roundDone.await()
            delay(200)
            runtime.stop()

            coVerify(exactly = 2) { executor.execute(any(), any(), any()) }
        }

    @Test
    fun `first task accepted sets in-round watermark so second with same group is blocked`() =
        runTest(timeout = 60.seconds) {
            // 20 accepted, then 20+5 >= 22 blocks the second.
            val taskA = makeTask("task-A", iterationNumber = 20, separationGroupKey = "grp", iterationDelta = 5)
            val taskB = makeTask("task-B", iterationNumber = 22, separationGroupKey = "grp", iterationDelta = 5)
            val resultPath = java.nio.file.Files.createTempFile("result", ".zip")
            resultPath.toFile().writeText("r")

            val assigner = mockk<AssignerClient>()
            val executor = mockk<TaskExecutor>()
            val history = mockk<TaskHistory>(relaxed = true)

            coEvery { history.hasFailure(any()) } returns false
            coEvery { history.lastIndexForGroup("grp") } returns null

            val roundDone = CompletableDeferred<Unit>()
            var assignCount = 0
            coEvery { assigner.assign(any()) } coAnswers {
                assignCount++
                if (assignCount == 1) AgentAssignment("agent-1", listOf(taskA, taskB))
                else { roundDone.complete(Unit); delay(2000); AgentAssignment("agent-1", emptyList()) }
            }

            coEvery { executor.start() } just Runs
            val executedTaskIds = mutableListOf<String>()
            coEvery { executor.execute(any(), any(), any()) } coAnswers {
                executedTaskIds.add(firstArg<AgentTask>().taskId)
                resultPath
            }
            coEvery { assigner.propose(any()) } coAnswers {
                AgentProposalDecision("agent-1", firstArg<AgentProposal>().iterationId, upload = null)
            }

            val runtime = createRuntime(assigner, executor, history)
            runtime.start()
            roundDone.await()
            delay(200)
            runtime.stop()

            // Only task-A (the first in the batch) is executed; task-B falls under A's watermark.
            assertEquals(1, executedTaskIds.size)
            assertEquals("task-A", executedTaskIds.single())
        }
}
