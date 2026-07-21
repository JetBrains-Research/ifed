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
import org.jetbrains.ifed.dataset.chronicleQueue.ChronicleQueueDatasetStorage
import org.jetbrains.ifed.dataset.chronicleQueue.ChronicleQueueDatasetStorageContext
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
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.seconds

// AgentRuntime + real TaskHistoryStorage round-trip: participation persists, later filters read it back
class SeparationHistoryIntegrationTest {

    @TempDir
    lateinit var tempDir: Path

    @AfterEach
    fun cleanup() {
        clearAllMocks()
    }

    private fun createRealHistory(dir: Path): TaskHistoryStorage {
        val storage = ChronicleQueueDatasetStorage(ChronicleQueueDatasetStorageContext(datastoreDir = dir))
        return TaskHistoryStorage(storage, RetentionPolicy())
    }

    private fun createRuntime(
        assigner: AssignerClient,
        executor: TaskExecutor,
        history: TaskHistory,
        datasets: DatasetStorage = mockk(relaxed = true),
    ): AgentRuntime {
        every { datasets.list() } returns emptyList()
        val ctx = AgentRuntimeContext(
            population = "test-pop",
            version = Version(major = 1, minor = 0, patch = 0),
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

    private fun makeTask(
        taskId: String,
        iterationNumber: Long,
        iterationId: String = "iter-$taskId-$iterationNumber",
        separationGroupKey: String? = null,
        separationBaseIndex: Long = 0,
        iterationDelta: Long = 5,
    ): AgentTask = AgentTask(
        taskId = taskId,
        iterationId = iterationId,
        iterationNumber = iterationNumber,
        population = Population(name = "test-pop", cardinality = 10, version = VersionRange.of("1.0.0")),
        engine = ComputationEngine(type = ExecutionEngineType.KOTLIN),
        policy = ComputationPolicy(
            dataAvailability = emptyList(),
            assignSeparation = AssignSeparationPolicy(
                iterationDelta = iterationDelta,
                separationGroupKey = separationGroupKey,
                separationBaseIndex = separationBaseIndex,
            ),
            require = Requirements(),
        ),
        plan = ArtifactReference(path = "plan", checksum = "plan-cs"),
        state = ArtifactReference(path = "state", checksum = "state-cs"),
        storage = ArtifactStorageSpec.Fs(rootDir = tempDir),
    )

    // Scenario 1: participate in task-A iteration 10 → real history persisted →
    // task-A iteration 14 (delta=5 → 10+5≥14) is skipped by next runtime instance reading real storage.
    @Test
    fun `participated task written to real storage blocks a too-close subsequent offer`(@TempDir historyDir: Path) =
        runTest(timeout = 180.seconds) {
            // Phase 1: participate in iteration 10 so history is written.
            val taskA1 = makeTask("task-A", iterationNumber = 10, iterationDelta = 5)
            val resultPath = java.nio.file.Files.createTempFile("result", ".zip")
            resultPath.toFile().writeText("result")

            val assigner1 = mockk<AssignerClient>()
            val executor1 = mockk<TaskExecutor>()
            val submittedA1 = CompletableDeferred<Unit>()

            val round1Done = CompletableDeferred<Unit>()
            var assignCount1 = 0
            coEvery { assigner1.assign(any()) } coAnswers {
                assignCount1++
                if (assignCount1 == 1) AgentAssignment("agent-1", listOf(taskA1))
                else { round1Done.complete(Unit); delay(2000); AgentAssignment("agent-1", emptyList()) }
            }
            coEvery { executor1.start() } just Runs
            coEvery { executor1.execute(taskA1, any(), any()) } returns resultPath
            coEvery { assigner1.propose(any()) } returns AgentProposalDecision(
                agentId = "agent-1",
                iterationId = taskA1.iterationId,
                upload = AgentProposalUpload(path = "upload-A1", storage = taskA1.storage),
            )
            coEvery { assigner1.submit(any()) } coAnswers {
                submittedA1.complete(Unit)
                true
            }

            val history1 = createRealHistory(historyDir)
            val runtime1 = createRuntime(assigner1, executor1, history1)
            runtime1.start()
            round1Done.await()
            runtime1.stop()
            history1.close()

            // Verify the effective index was persisted under the taskId group (null groupKey → taskId).
            val history2 = createRealHistory(historyDir)
            val persisted = history2.lastIndexForGroup("task-A")
            assertEquals(10L, persisted, "real storage must hold the participated iteration index")
            history2.close()

            // Phase 2: new runtime with same real storage; offer iteration 14 (10+5≥14 → SKIP).
            val taskA2 = makeTask("task-A", iterationNumber = 14, iterationDelta = 5)
            val assigner2 = mockk<AssignerClient>()
            val executor2 = mockk<TaskExecutor>()
            val secondRoundDone = CompletableDeferred<Unit>()

            var assignCount2 = 0
            coEvery { assigner2.assign(any()) } coAnswers {
                assignCount2++
                if (assignCount2 == 1) AgentAssignment("agent-1", listOf(taskA2))
                else {
                    secondRoundDone.complete(Unit)
                    delay(2000)
                    AgentAssignment("agent-1", emptyList())
                }
            }
            coEvery { executor2.start() } just Runs

            val history3 = createRealHistory(historyDir)
            val runtime2 = createRuntime(assigner2, executor2, history3)
            runtime2.start()
            secondRoundDone.await()
            delay(50)
            runtime2.stop()
            history3.close()

            coVerify(exactly = 0) { executor2.execute(any(), any(), any()) }
        }

    // Scenario 2: after participating in iteration 10, iteration 20 (10+5=15 < 20) is allowed.
    @Test
    fun `participated task written to real storage allows a far-enough subsequent offer`(@TempDir historyDir: Path) =
        runTest(timeout = 180.seconds) {
            val taskA1 = makeTask("task-A", iterationNumber = 10, iterationDelta = 5)
            val resultPath = java.nio.file.Files.createTempFile("result", ".zip")
            resultPath.toFile().writeText("result")

            val assigner1 = mockk<AssignerClient>()
            val executor1 = mockk<TaskExecutor>()
            val submittedA1 = CompletableDeferred<Unit>()

            val round1Done = CompletableDeferred<Unit>()
            var assignCount1 = 0
            coEvery { assigner1.assign(any()) } coAnswers {
                assignCount1++
                if (assignCount1 == 1) AgentAssignment("agent-1", listOf(taskA1))
                else { round1Done.complete(Unit); delay(2000); AgentAssignment("agent-1", emptyList()) }
            }
            coEvery { executor1.start() } just Runs
            coEvery { executor1.execute(taskA1, any(), any()) } returns resultPath
            coEvery { assigner1.propose(any()) } returns AgentProposalDecision(
                agentId = "agent-1",
                iterationId = taskA1.iterationId,
                upload = AgentProposalUpload(path = "upload-A1", storage = taskA1.storage),
            )
            coEvery { assigner1.submit(any()) } coAnswers {
                submittedA1.complete(Unit)
                true
            }

            val history1 = createRealHistory(historyDir)
            val runtime1 = createRuntime(assigner1, executor1, history1)
            runtime1.start()
            round1Done.await()
            runtime1.stop()
            history1.close()

            // Phase 2: offer iteration 20 (10+5=15 < 20 → ALLOW).
            val taskA2 = makeTask("task-A", iterationNumber = 20, iterationDelta = 5)
            val resultPath2 = java.nio.file.Files.createTempFile("result2", ".zip")
            resultPath2.toFile().writeText("result2")

            val assigner2 = mockk<AssignerClient>()
            val executor2 = mockk<TaskExecutor>()
            val executedA2 = CompletableDeferred<Unit>()

            var assignCount2 = 0
            coEvery { assigner2.assign(any()) } coAnswers {
                assignCount2++
                if (assignCount2 == 1) AgentAssignment("agent-1", listOf(taskA2))
                else { delay(2000); AgentAssignment("agent-1", emptyList()) }
            }
            coEvery { executor2.start() } just Runs
            coEvery { executor2.execute(taskA2, any(), any()) } coAnswers {
                executedA2.complete(Unit)
                resultPath2
            }
            coEvery { assigner2.propose(any()) } returns AgentProposalDecision(
                agentId = "agent-1",
                iterationId = taskA2.iterationId,
                upload = null,
            )

            val history2 = createRealHistory(historyDir)
            val runtime2 = createRuntime(assigner2, executor2, history2)
            runtime2.start()
            executedA2.await()
            runtime2.stop()
            history2.close()

            coVerify { executor2.execute(taskA2, any(), any()) }
        }

    // Scenario 3: shared explicit separationGroupKey spans two different taskIds.
    // Participate under "shared-grp" in task-A iteration 10 → task-B iteration 14 under same group is skipped.
    @Test
    fun `shared separationGroupKey persisted in real storage separates across different task IDs`(@TempDir historyDir: Path) =
        runTest(timeout = 180.seconds) {
            // task-A with explicit group "shared-grp", iteration 10, base 0, delta 5.
            val taskA = makeTask(
                taskId = "task-A",
                iterationNumber = 10,
                separationGroupKey = "shared-grp",
                separationBaseIndex = 0,
                iterationDelta = 5,
            )
            val resultPath = java.nio.file.Files.createTempFile("result", ".zip")
            resultPath.toFile().writeText("result")

            val assigner1 = mockk<AssignerClient>()
            val executor1 = mockk<TaskExecutor>()
            val submittedA = CompletableDeferred<Unit>()

            val roundADone = CompletableDeferred<Unit>()
            var assignCount1 = 0
            coEvery { assigner1.assign(any()) } coAnswers {
                assignCount1++
                if (assignCount1 == 1) AgentAssignment("agent-1", listOf(taskA))
                else { roundADone.complete(Unit); delay(2000); AgentAssignment("agent-1", emptyList()) }
            }
            coEvery { executor1.start() } just Runs
            coEvery { executor1.execute(taskA, any(), any()) } returns resultPath
            coEvery { assigner1.propose(any()) } returns AgentProposalDecision(
                agentId = "agent-1",
                iterationId = taskA.iterationId,
                upload = AgentProposalUpload(path = "upload-A", storage = taskA.storage),
            )
            coEvery { assigner1.submit(any()) } coAnswers {
                submittedA.complete(Unit)
                true
            }

            val history1 = createRealHistory(historyDir)
            val runtime1 = createRuntime(assigner1, executor1, history1)
            runtime1.start()
            roundADone.await()
            runtime1.stop()
            history1.close()

            // Verify storage keyed on the explicit group, not the taskId.
            val historyCheck = createRealHistory(historyDir)
            assertEquals(10L, historyCheck.lastIndexForGroup("shared-grp"))
            assertNull(historyCheck.lastIndexForGroup("task-A"), "storage is group-keyed, not taskId-keyed")
            historyCheck.close()

            // task-B with same explicit group "shared-grp", iteration 14 (10+5≥14 → SKIP).
            val taskB = makeTask(
                taskId = "task-B",
                iterationNumber = 14,
                separationGroupKey = "shared-grp",
                separationBaseIndex = 0,
                iterationDelta = 5,
            )

            val assigner2 = mockk<AssignerClient>()
            val executor2 = mockk<TaskExecutor>()
            val secondRoundDone = CompletableDeferred<Unit>()

            var assignCount2 = 0
            coEvery { assigner2.assign(any()) } coAnswers {
                assignCount2++
                if (assignCount2 == 1) AgentAssignment("agent-1", listOf(taskB))
                else {
                    secondRoundDone.complete(Unit)
                    delay(2000)
                    AgentAssignment("agent-1", emptyList())
                }
            }
            coEvery { executor2.start() } just Runs

            val history2 = createRealHistory(historyDir)
            val runtime2 = createRuntime(assigner2, executor2, history2)
            runtime2.start()
            secondRoundDone.await()
            delay(50)
            runtime2.stop()
            history2.close()

            coVerify(exactly = 0) { executor2.execute(any(), any(), any()) }
        }
}
