package org.jetbrains.ifed.agent.core

import io.mockk.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.assigner.api.http.*
import org.jetbrains.ifed.assigner.client.AssignerClient
import org.jetbrains.ifed.common.types.AssignSeparationPolicy
import org.jetbrains.ifed.common.types.Capabilities
import org.jetbrains.ifed.common.types.ComputationPolicy
import org.jetbrains.ifed.common.types.DataAvailabilityPolicy
import org.jetbrains.ifed.common.types.EngineCapabilities
import org.jetbrains.ifed.common.types.HardwareCapabilities
import org.jetbrains.ifed.common.types.Requirements
import org.jetbrains.ifed.common.types.SystemCapabilities
import org.jetbrains.ifed.dataset.api.DatasetStorage
import org.jetbrains.ifed.dataset.api.RetentionPolicy
import org.jetbrains.ifed.engine.api.common.ComputationEngine
import org.jetbrains.ifed.population.Population
import org.jetbrains.ifed.population.Version
import org.jetbrains.ifed.population.VersionRange
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Duration
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/**
 * Tests that [AgentRuntime.recordFailure] correctly tags the [ErrorPhase],
 * populates fields from the task, and still writes a [TaskEvent] of type FAILURE.
 *
 * These tests do NOT modify existing [AgentRuntimeTest] — they are a separate file.
 */
class AgentRuntimeErrorReportingTest {

  @TempDir
  lateinit var tempDir: Path

  @AfterEach
  fun cleanup() {
    clearAllMocks()
  }

  // ---- helpers ----------------------------------------------------------

  private fun createTestTask(
    taskId: String,
    iterationNumber: Long = 1L,
    population: String = "test-pop",
  ): AgentTask = AgentTask(
    taskId = taskId,
    iterationId = "iteration-$taskId-$iterationNumber",
    iterationNumber = iterationNumber,
    population = Population(
      name = population,
      cardinality = 10,
      version = VersionRange.of("1.0.0"),
    ),
    engine = ComputationEngine(type = org.jetbrains.ifed.engine.api.common.ExecutionEngineType.KOTLIN),
    policy = ComputationPolicy(
      dataAvailability = emptyList<DataAvailabilityPolicy>(),
      assignSeparation = AssignSeparationPolicy(0),
      require = Requirements(),
    ),
    plan = ArtifactReference(path = "plan-ref", checksum = "checksum-plan"),
    state = ArtifactReference(path = "source-ref", checksum = "checksum-source"),
    storage = ArtifactStorageSpec.Fs(rootDir = tempDir),
  )

  private fun createRuntime(
    assigner: AssignerClient = mockk(relaxed = true),
    executor: TaskExecutor = mockk(relaxed = true),
    history: TaskHistory = mockk(relaxed = true),
    errorReporter: ErrorReporter = NoopErrorReporter,
    datasets: DatasetStorage = mockk(relaxed = true),
  ): AgentRuntime {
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
    every { datasets.list() } returns emptyList()
    return AgentRuntime(ctx, assigner, executor, history, datasets, SystemLoadDetectorNoOp(), errorReporter)
  }

  // ---- FEDERATE phase ---------------------------------------------------

  @Test
  fun `recordFailure on FEDERATE phase enqueues report with phase=FEDERATE`() =
    runTest(timeout = 5000.milliseconds) {
      val capturedReports = mutableListOf<AgentErrorReport>()
      val fakeReporter = object : ErrorReporter {
        override fun enqueue(report: AgentErrorReport) { capturedReports.add(report) }
        override fun close() {}
      }

      val assigner = mockk<AssignerClient>()
      val executor = mockk<TaskExecutor>()
      val history = mockk<TaskHistory>(relaxed = true)
      val federateDone = CompletableDeferred<Unit>()

      val task = createTestTask(taskId = "task-federate", iterationNumber = 3L, population = "pop-fed")

      var assignCallCount = 0
      coEvery { assigner.assign(any()) } coAnswers {
        assignCallCount++
        if (assignCallCount == 1) AgentAssignment("agent-fed", listOf(task))
        else { delay(1000); AgentAssignment("agent-fed", emptyList()) }
      }
      coEvery { executor.start() } just Runs
      coEvery { executor.execute(task, any()) } throws RuntimeException("federate error")
      coEvery { history.append(match { it.type == TaskEventType.FAILURE }) } coAnswers {
        federateDone.complete(Unit)
      }

      val runtime = createRuntime(assigner = assigner, executor = executor, history = history,
        errorReporter = fakeReporter)
      runtime.start()

      federateDone.await()
      runtime.stop()

      assertTrue(capturedReports.isNotEmpty(), "Expected at least one error report")
      val report = capturedReports.first()
      assertEquals(ErrorPhase.FEDERATE, report.phase)
      assertEquals("task-federate", report.taskId)
      assertEquals("iteration-task-federate-3", report.iterationId)
      assertEquals(3L, report.iterationNumber)
      assertEquals("pop-fed", report.population)
      assertEquals("agent-fed", report.agentId)
      assertTrue(report.timestamp > 0L, "Timestamp must be positive")
      // An unclassified RuntimeException thrown during FEDERATE phase becomes ENGINE_CRASH.
      assertEquals(ErrorCategory.ENGINE_CRASH, report.category)
    }

  // ---- PROPOSE phase ----------------------------------------------------

  @Test
  fun `recordFailure on PROPOSE phase enqueues report with phase=PROPOSE`() =
    runTest(timeout = 5000.milliseconds) {
      val capturedReports = mutableListOf<AgentErrorReport>()
      val fakeReporter = object : ErrorReporter {
        override fun enqueue(report: AgentErrorReport) { capturedReports.add(report) }
        override fun close() {}
      }

      val assigner = mockk<AssignerClient>()
      val executor = mockk<TaskExecutor>()
      val history = mockk<TaskHistory>(relaxed = true)
      val proposeDone = CompletableDeferred<Unit>()

      val task = createTestTask(taskId = "task-propose", iterationNumber = 5L)
      val resultPath = java.nio.file.Files.createTempFile("result", ".zip")
      resultPath.toFile().writeText("data")

      var assignCallCount = 0
      coEvery { assigner.assign(any()) } coAnswers {
        assignCallCount++
        if (assignCallCount == 1) AgentAssignment("agent-pro", listOf(task))
        else { delay(1000); AgentAssignment("agent-pro", emptyList()) }
      }
      coEvery { executor.start() } just Runs
      coEvery { executor.execute(task, any()) } returns resultPath
      coEvery { assigner.propose(any()) } throws RuntimeException("propose error")
      coEvery { history.append(match { it.type == TaskEventType.FAILURE }) } coAnswers {
        proposeDone.complete(Unit)
      }

      val runtime = createRuntime(assigner = assigner, executor = executor, history = history,
        errorReporter = fakeReporter)
      runtime.start()

      proposeDone.await()
      runtime.stop()

      assertTrue(capturedReports.isNotEmpty(), "Expected at least one error report")
      val report = capturedReports.first()
      assertEquals(ErrorPhase.PROPOSE, report.phase)
      assertEquals("task-propose", report.taskId)
      assertEquals(5L, report.iterationNumber)
    }

  // ---- UPLOAD phase -----------------------------------------------------

  @Test
  fun `recordFailure on UPLOAD phase enqueues report with phase=UPLOAD`() =
    runTest(timeout = 5000.milliseconds) {
      val capturedReports = mutableListOf<AgentErrorReport>()
      val fakeReporter = object : ErrorReporter {
        override fun enqueue(report: AgentErrorReport) { capturedReports.add(report) }
        override fun close() {}
      }

      val assigner = mockk<AssignerClient>()
      val executor = mockk<TaskExecutor>()
      val history = mockk<TaskHistory>(relaxed = true)
      val uploadDone = CompletableDeferred<Unit>()

      val task = createTestTask(taskId = "task-upload", iterationNumber = 7L)
      val resultPath = java.nio.file.Files.createTempFile("result", ".zip")
      resultPath.toFile().writeText("data")

      // Use a FILE (not a directory) as rootDir to make the Fs storage fail during write.
      // FileStorage.write() resolves paths under rootDir; when rootDir is a file,
      // mkdirs() on the parent (which is a file path treated as dir) will fail or the
      // path resolution will produce an IOException.
      val fileAsRootDir = java.nio.file.Files.createTempFile(tempDir, "broken-root", ".bin")
      val brokenStorage = ArtifactStorageSpec.Fs(rootDir = fileAsRootDir)
      val uploadTask = task.copy(storage = brokenStorage)

      var assignCallCount = 0
      coEvery { assigner.assign(any()) } coAnswers {
        assignCallCount++
        if (assignCallCount == 1) AgentAssignment("agent-upl", listOf(uploadTask))
        else { delay(1000); AgentAssignment("agent-upl", emptyList()) }
      }
      coEvery { executor.start() } just Runs
      coEvery { executor.execute(uploadTask, any()) } returns resultPath
      coEvery { assigner.propose(any()) } returns AgentProposalDecision(
        agentId = "agent-upl",
        iterationId = uploadTask.iterationId,
        upload = AgentProposalUpload(path = "state-1", storage = brokenStorage)
      )
      coEvery { history.append(match { it.type == TaskEventType.FAILURE }) } coAnswers {
        uploadDone.complete(Unit)
      }

      val runtime = createRuntime(assigner = assigner, executor = executor, history = history,
        errorReporter = fakeReporter)
      runtime.start()

      uploadDone.await()
      runtime.stop()

      assertTrue(capturedReports.isNotEmpty(), "Expected at least one error report")
      val report = capturedReports.first()
      assertEquals(ErrorPhase.UPLOAD, report.phase)
      assertEquals("task-upload", report.taskId)
    }

  // ---- SUBMIT phase -----------------------------------------------------

  @Test
  fun `recordFailure on SUBMIT phase enqueues report with phase=SUBMIT`() =
    runTest(timeout = 5000.milliseconds) {
      val capturedReports = mutableListOf<AgentErrorReport>()
      val fakeReporter = object : ErrorReporter {
        override fun enqueue(report: AgentErrorReport) { capturedReports.add(report) }
        override fun close() {}
      }

      val assigner = mockk<AssignerClient>()
      val executor = mockk<TaskExecutor>()
      val history = mockk<TaskHistory>(relaxed = true)
      val submitDone = CompletableDeferred<Unit>()

      val task = createTestTask(taskId = "task-submit", iterationNumber = 9L)
      val resultPath = java.nio.file.Files.createTempFile("result", ".zip")
      resultPath.toFile().writeText("data")

      var assignCallCount = 0
      coEvery { assigner.assign(any()) } coAnswers {
        assignCallCount++
        if (assignCallCount == 1) AgentAssignment("agent-sub", listOf(task))
        else { delay(1000); AgentAssignment("agent-sub", emptyList()) }
      }
      coEvery { executor.start() } just Runs
      coEvery { executor.execute(task, any()) } returns resultPath
      coEvery { assigner.propose(any()) } returns AgentProposalDecision(
        agentId = "agent-sub",
        iterationId = task.iterationId,
        upload = AgentProposalUpload(path = "state-1", storage = task.storage)
      )
      // Upload succeeds (file already at tempDir), but submit throws -> SUBMIT phase
      coEvery { assigner.submit(any()) } throws RuntimeException("submit error")
      coEvery { history.append(match { it.type == TaskEventType.FAILURE }) } coAnswers {
        submitDone.complete(Unit)
      }

      val runtime = createRuntime(assigner = assigner, executor = executor, history = history,
        errorReporter = fakeReporter)
      runtime.start()

      submitDone.await()
      runtime.stop()

      assertTrue(capturedReports.isNotEmpty(), "Expected at least one error report")
      val report = capturedReports.first()
      assertEquals(ErrorPhase.SUBMIT, report.phase)
      assertEquals("task-submit", report.taskId)
    }

  // ---- TaskEvent FAILURE is still written ------------------------------

  @Test
  fun `recordFailure on FEDERATE still writes TaskEvent of type FAILURE`() =
    runTest(timeout = 5000.milliseconds) {
      val fakeReporter = object : ErrorReporter {
        override fun enqueue(report: AgentErrorReport) {}
        override fun close() {}
      }

      val assigner = mockk<AssignerClient>()
      val executor = mockk<TaskExecutor>()
      val history = mockk<TaskHistory>(relaxed = true)
      val failureRecorded = CompletableDeferred<Unit>()

      val task = createTestTask(taskId = "task-ev-fail", iterationNumber = 2L)

      var assignCallCount = 0
      coEvery { assigner.assign(any()) } coAnswers {
        assignCallCount++
        if (assignCallCount == 1) AgentAssignment("agent-ev", listOf(task))
        else { delay(1000); AgentAssignment("agent-ev", emptyList()) }
      }
      coEvery { executor.start() } just Runs
      coEvery { executor.execute(task, any()) } throws RuntimeException("ev fail")
      coEvery { history.append(match { it.type == TaskEventType.FAILURE }) } coAnswers {
        failureRecorded.complete(Unit)
      }

      val runtime = createRuntime(assigner = assigner, executor = executor, history = history,
        errorReporter = fakeReporter)
      runtime.start()

      failureRecorded.await()
      runtime.stop()

      coVerify {
        history.append(match {
          it.taskId == "task-ev-fail" &&
            it.iterationId == "iteration-task-ev-fail-2" &&
            it.iterationNumber == 2L &&
            it.type == TaskEventType.FAILURE
        })
      }
    }

  // ---- category classification (no free-form message is transmitted) ------

  @Test
  fun `report carries only a closed ErrorCategory and no message field`() =
    runTest(timeout = 5000.milliseconds) {
      val capturedReports = mutableListOf<AgentErrorReport>()
      val fakeReporter = object : ErrorReporter {
        override fun enqueue(report: AgentErrorReport) { capturedReports.add(report) }
        override fun close() {}
      }

      val assigner = mockk<AssignerClient>()
      val executor = mockk<TaskExecutor>()
      val history = mockk<TaskHistory>(relaxed = true)
      val done = CompletableDeferred<Unit>()

      val task = createTestTask(taskId = "task-sanit")
      // Use a sensitive message to prove it is never embedded in the report.
      val rawMessage = "cannot read file /home/alice/secret.txt"

      var assignCallCount = 0
      coEvery { assigner.assign(any()) } coAnswers {
        assignCallCount++
        if (assignCallCount == 1) AgentAssignment("agent-san", listOf(task))
        else { delay(1000); AgentAssignment("agent-san", emptyList()) }
      }
      coEvery { executor.start() } just Runs
      coEvery { executor.execute(task, any()) } throws RuntimeException(rawMessage)
      coEvery { history.append(match { it.type == TaskEventType.FAILURE }) } coAnswers {
        done.complete(Unit)
      }

      val runtime = createRuntime(assigner = assigner, executor = executor, history = history,
        errorReporter = fakeReporter)
      runtime.start()

      done.await()
      runtime.stop()

      assertTrue(capturedReports.isNotEmpty())
      val report = capturedReports.first()
      // FEDERATE phase + unclassified RuntimeException → ENGINE_CRASH.
      assertEquals(ErrorCategory.ENGINE_CRASH, report.category)
      // The data class has no `message` field — compile-time guarantee via signature below.
      val fieldNames = AgentErrorReport::class.java.declaredFields.map { it.name }.toSet()
      assertTrue("message" !in fieldNames, "AgentErrorReport must not contain a `message` field")
    }

  // ---- error reporter is closed when runtime is closed -----------------

  @Test
  fun `close of runtime closes the error reporter`() = runTest(timeout = 5000.milliseconds) {
    var closeCalled = false
    val fakeReporter = object : ErrorReporter {
      override fun enqueue(report: AgentErrorReport) {}
      override fun close() { closeCalled = true }
    }

    val assigner = mockk<AssignerClient>()
    coEvery { assigner.assign(any()) } coAnswers {
      delay(1000); AgentAssignment("agent-cl", emptyList())
    }

    val runtime = createRuntime(assigner = assigner, errorReporter = fakeReporter)
    runtime.start()
    delay(50)
    runtime.close()

    assertTrue(closeCalled, "ErrorReporter.close() must be called when runtime is closed")
  }
}
