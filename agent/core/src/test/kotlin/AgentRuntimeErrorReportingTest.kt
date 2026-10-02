package org.jetbrains.ifed.agent.core

import io.mockk.*
import org.jetbrains.ifed.common.serialize.jsonMapper
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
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
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.io.IOException
import java.nio.file.Path
import java.time.Duration
import org.jetbrains.ifed.engine.api.common.*
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * Tests that [AgentRuntime.recordFailure] correctly tags the [ErrorPhase],
 * populates fields from the task, and still writes a [TaskEvent] of type FAILURE.
 */
class AgentRuntimeErrorReportingTest {

  @ParameterizedTest
  @ValueSource(strings = ["PLAN_DOWNLOAD", "INPUT_STATE_DOWNLOAD"])
  fun `download reports retain operation and retries and prevent repeating the iteration`(stageName: String) = runTest {
    val stage = ExecutionStage.valueOf(stageName)
    val task = createTestTask("download")
    val assigner = mockk<AssignerClient>(relaxed = true)
    val executor = mockk<TaskExecutor>(relaxed = true)
    val history = mockk<TaskHistory>(relaxed = true)
    val nextPoll = CompletableDeferred<Unit>()
    var polls = 0
    var failed = false
    coEvery { assigner.assign(any()) } coAnswers {
      if (++polls <= 2) AgentAssignment("agent", listOf(task))
      else { nextPoll.complete(Unit); delay(1000); AgentAssignment("agent", emptyList()) }
    }
    coEvery { history.hasFailure(task.iterationId) } coAnswers { failed }
    coEvery { history.append(any()) } coAnswers { failed = true }
    val cause = org.jetbrains.ifed.artifactStorage.api.StorageRetriesExhaustedException(
      org.jetbrains.ifed.artifactStorage.factory.HttpStorageException(503, "PRIVATE_URL PRIVATE_BODY PRIVATE_TOKEN"))
    coEvery { executor.execute(task, any(), any()) } throws ArtifactTransferFailure(stage, cause)
    val reports = captureReports(assigner)
    val runtime = createRuntime(assigner, executor, history)
    runtime.start()
    try { nextPoll.await() } finally { runtime.stop() }
    coVerify(exactly = 1) { executor.execute(task, any(), any()) }
    val report = reports.single()
    assertEquals(ErrorPhase.DOWNLOAD, report.phase)
    assertEquals(stage, report.stage)
    assertEquals(FailureReason.ARTIFACT_STORAGE_UNAVAILABLE, report.reason)
    assertEquals(ErrorCategory.NETWORK, report.category)
    assertEquals(true, report.context?.retriesExhausted)
    assertTrue(!jsonMapper().writeValueAsString(report).contains("PRIVATE_"))
  }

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
    return AgentRuntime(ctx, assigner, executor, history, datasets, SystemLoadDetectorNoOp())
  }

  /**
   * Wires `assigner.abort(...)` to append into the returned list, so tests can
   * inspect what the runtime sent after `recordFailure` fires.
   */
  private fun captureReports(assigner: AssignerClient): MutableList<AgentAbort> {
    val captured = mutableListOf<AgentAbort>()
    coEvery { assigner.abort(any()) } coAnswers {
      captured.addAll(firstArg<AgentAbortBatch>().entries)
    }
    return captured
  }

  // ---- FEDERATE phase ---------------------------------------------------

  @Test
  fun `recordFailure on FEDERATE phase reports with phase=FEDERATE`() =
    runTest(timeout = 60.seconds) {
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
      val capturedReports = captureReports(assigner)
      coEvery { executor.start() } just Runs
      coEvery { executor.execute(task, any()) } throws RuntimeException("federate error")
      coEvery { history.append(match { it.type == TaskEventType.FAILURE }) } coAnswers {
        federateDone.complete(Unit)
      }

      val runtime = createRuntime(assigner = assigner, executor = executor, history = history)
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
      // An unclassified RuntimeException stays UNKNOWN — phase does not promote it.
      assertEquals(ErrorCategory.UNKNOWN, report.category)
    }

  // ---- PROPOSE phase ----------------------------------------------------

  @Test
  fun `recordFailure on PROPOSE phase reports with phase=PROPOSE`() =
    runTest(timeout = 60.seconds) {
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
      val capturedReports = captureReports(assigner)
      coEvery { executor.start() } just Runs
      coEvery { executor.execute(task, any()) } returns resultOwner(resultPath)
      coEvery { assigner.propose(any()) } throws RuntimeException("propose error")
      coEvery { history.append(match { it.type == TaskEventType.FAILURE }) } coAnswers {
        proposeDone.complete(Unit)
      }

      val runtime = createRuntime(assigner = assigner, executor = executor, history = history)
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
  fun `recordFailure on UPLOAD phase reports with phase=UPLOAD`() =
    runTest(timeout = 60.seconds) {
      val assigner = mockk<AssignerClient>()
      val executor = mockk<TaskExecutor>()
      val history = mockk<TaskHistory>(relaxed = true)
      val uploadDone = CompletableDeferred<Unit>()

      val task = createTestTask(taskId = "task-upload", iterationNumber = 7L)
      val resultPath = java.nio.file.Files.createTempFile("result", ".zip")
      resultPath.toFile().writeText("data")

      // Use a FILE (not a directory) as rootDir to make the Fs storage fail during write.
      val fileAsRootDir = java.nio.file.Files.createTempFile(tempDir, "broken-root", ".bin")
      val brokenStorage = ArtifactStorageSpec.Fs(rootDir = fileAsRootDir)
      val uploadTask = task.copy(storage = brokenStorage)

      var assignCallCount = 0
      coEvery { assigner.assign(any()) } coAnswers {
        assignCallCount++
        if (assignCallCount == 1) AgentAssignment("agent-upl", listOf(uploadTask))
        else { delay(1000); AgentAssignment("agent-upl", emptyList()) }
      }
      val capturedReports = captureReports(assigner)
      coEvery { executor.start() } just Runs
      coEvery { executor.execute(uploadTask, any()) } returns resultOwner(resultPath)
      coEvery { assigner.propose(any()) } returns AgentProposalDecision(
        agentId = "agent-upl",
        iterationId = uploadTask.iterationId,
        upload = AgentProposalUpload(path = "state-1", storage = brokenStorage)
      )
      coEvery { history.append(match { it.type == TaskEventType.FAILURE }) } coAnswers {
        uploadDone.complete(Unit)
      }

      val runtime = createRuntime(assigner = assigner, executor = executor, history = history)
      runtime.start()

      uploadDone.await()
      runtime.stop()

      assertTrue(capturedReports.isNotEmpty(), "Expected at least one error report")
      val report = capturedReports.first()
      assertEquals(ErrorPhase.UPLOAD, report.phase)
      assertEquals(ExecutionStage.RESULT_UPLOAD, report.stage)
      assertEquals(FailureReason.ARTIFACT_LOCAL_IO_FAILED, report.reason)
      assertEquals(ErrorCategory.ARTIFACT_STORAGE, report.category)
      assertEquals("task-upload", report.taskId)
    }

  // ---- SUBMIT phase -----------------------------------------------------

  @Test
  fun `recordFailure on SUBMIT phase reports with phase=SUBMIT`() =
    runTest(timeout = 60.seconds) {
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
      val capturedReports = captureReports(assigner)
      coEvery { executor.start() } just Runs
      coEvery { executor.execute(task, any()) } returns resultOwner(resultPath)
      coEvery { assigner.propose(any()) } returns AgentProposalDecision(
        agentId = "agent-sub",
        iterationId = task.iterationId,
        upload = AgentProposalUpload(path = "state-1", storage = task.storage)
      )
      coEvery { assigner.submit(any()) } throws RuntimeException("submit error")
      coEvery { history.append(match { it.type == TaskEventType.FAILURE }) } coAnswers {
        submitDone.complete(Unit)
      }

      val runtime = createRuntime(assigner = assigner, executor = executor, history = history)
      runtime.start()

      submitDone.await()
      runtime.stop()

      assertTrue(capturedReports.isNotEmpty(), "Expected at least one error report")
      val report = capturedReports.first()
      assertEquals(ErrorPhase.SUBMIT, report.phase)
      assertEquals("task-submit", report.taskId)
    }

  // ---- TaskEvent FAILURE is still written ------------------------------

  @ParameterizedTest
  @ValueSource(strings = ["history", "history-and-report", "cancellation"])
  fun `history errors do not replace the task diagnostic or swallow cancellation`(scenario: String) =
    runTest(timeout = 60.seconds) {
      val assigner = mockk<AssignerClient>()
      val executor = mockk<TaskExecutor>()
      val history = mockk<TaskHistory>(relaxed = true)
      val nextPoll = CompletableDeferred<Unit>()
      val task = createTestTask("history-error")
      val context = FailureContext(null, listOf(FieldObservation(
        DiagnosticField(DiagnosticSubject.SOURCE_OUTPUT, null, "x"), null,
        TensorDescription(DiagnosticType.FLOAT32, listOf(0L)))))

      var assignCalls = 0
      coEvery { assigner.assign(any()) } coAnswers {
        if (++assignCalls == 1) AgentAssignment("agent-history", listOf(task))
        else {
          nextPoll.complete(Unit)
          delay(1000)
          AgentAssignment("agent-history", emptyList())
        }
      }
      val reports = mutableListOf<AgentAbort>()
      coEvery { assigner.abort(any()) } coAnswers {
        reports.addAll(firstArg<AgentAbortBatch>().entries)
        if (scenario == "history-and-report") throw IOException("private-report-error")
      }
      coEvery { executor.start() } just Runs
      coEvery { executor.execute(task, any()) } throws ExecutionFailure(
        FailureReason.SOURCE_EMPTY, ExecutionStage.SOURCE_PREPARATION,
        IllegalStateException("private-task-error"), context)
      coEvery { history.append(any()) } throws if (scenario == "cancellation") {
        CancellationException("cancelled")
      } else {
        IOException("private-history-error")
      }

      val runtime = createRuntime(assigner = assigner, executor = executor, history = history)
      runtime.start()
      try {
        nextPoll.await()
      } finally {
        runtime.stop()
      }

      coVerify(exactly = 1) { history.append(match { it.type == TaskEventType.FAILURE }) }
      coVerify(exactly = 1) { executor.execute(task, any()) }
      if (scenario == "cancellation") {
        coVerify(exactly = 0) { assigner.abort(any()) }
      } else {
        coVerify(exactly = 1) { assigner.abort(any()) }
        val report = reports.single()
        assertEquals(task.iterationId, report.iterationId)
        assertEquals(ErrorPhase.FEDERATE, report.phase)
        assertEquals(ErrorCategory.INVALID_CONFIG, report.category)
        assertEquals(FailureReason.SOURCE_EMPTY, report.reason)
        assertEquals(ExecutionStage.SOURCE_PREPARATION, report.stage)
        assertEquals(context, report.context)
        assertTrue(!jsonMapper().writeValueAsString(report).contains("private-"))
      }
    }

  @Test
  fun `recordFailure on FEDERATE still writes TaskEvent of type FAILURE`() =
    runTest(timeout = 60.seconds) {
      val assigner = mockk<AssignerClient>(relaxed = true)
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

      val runtime = createRuntime(assigner = assigner, executor = executor, history = history)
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
    runTest(timeout = 60.seconds) {
      val assigner = mockk<AssignerClient>()
      val executor = mockk<TaskExecutor>()
      val history = mockk<TaskHistory>(relaxed = true)
      val done = CompletableDeferred<Unit>()

      val task = createTestTask(taskId = "task-sanit")
      // Use a sensitive message to prove it is never embedded in the report.
      val rawMessage = "cannot read file /home/alice/secret.txt"
      val context = FailureContext(SourceLocation("plan.py", "source", 12), listOf(FieldObservation(
        DiagnosticField(DiagnosticSubject.SOURCE_OUTPUT, null, "x"), null, TensorDescription(DiagnosticType.FLOAT32, listOf(123, 4)))))

      var assignCallCount = 0
      coEvery { assigner.assign(any()) } coAnswers {
        assignCallCount++
        if (assignCallCount == 1) AgentAssignment("agent-san", listOf(task))
        else { delay(1000); AgentAssignment("agent-san", emptyList()) }
      }
      val capturedReports = captureReports(assigner)
      coEvery { executor.start() } just Runs
      coEvery { executor.execute(task, any()) } throws ExecutionFailure(
        FailureReason.SOURCE_ROW_COUNT_MISMATCH, ExecutionStage.SOURCE_PREPARATION, RuntimeException(rawMessage), context)
      coEvery { history.append(match { it.type == TaskEventType.FAILURE }) } coAnswers {
        done.complete(Unit)
      }

      val runtime = createRuntime(assigner = assigner, executor = executor, history = history)
      runtime.start()

      done.await()
      runtime.stop()

      assertTrue(capturedReports.isNotEmpty())
      val report = capturedReports.first()
      assertEquals(ErrorCategory.INVALID_CONFIG, report.category)
      assertEquals(FailureReason.SOURCE_ROW_COUNT_MISMATCH, report.reason)
      assertEquals(ExecutionStage.SOURCE_PREPARATION, report.stage)
      assertEquals(context, report.context)
      assertTrue(!jsonMapper().writeValueAsString(AgentAbortBatch(listOf(report))).contains(rawMessage))
      // The data class has no `message` field — compile-time guarantee via signature below.
      val fieldNames = AgentAbort::class.java.declaredFields.map { it.name }.toSet()
      assertTrue("message" !in fieldNames, "AgentAbort must not contain a `message` field")
    }
}
