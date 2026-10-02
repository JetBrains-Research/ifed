package org.jetbrains.ifed.agent.core

import io.mockk.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.artifactStorage.api.*
import org.jetbrains.ifed.artifactStorage.factory.createArtifactStorage
import org.jetbrains.ifed.assigner.api.http.*
import org.jetbrains.ifed.common.std.deleteRecursivelyNoFollow
import org.jetbrains.ifed.common.types.*
import org.jetbrains.ifed.dataset.api.DatasetStorage
import org.jetbrains.ifed.dataset.api.RetentionPolicy
import org.jetbrains.ifed.engine.api.agent.*
import org.jetbrains.ifed.engine.api.common.*
import org.jetbrains.ifed.population.Population
import org.jetbrains.ifed.population.Version
import org.jetbrains.ifed.population.VersionRange
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import kotlin.test.*
import kotlin.time.Duration.Companion.seconds

class AgentRuntimeCleanupTest {
  @TempDir lateinit var dir: Path

  @ParameterizedTest
  @CsvSource("FEDERATE,fail", "FEDERATE,cancel", "PROPOSE,fail", "PROPOSE,cancel", "PROPOSE,reject",
    "UPLOAD,fail", "UPLOAD,cancel", "SUBMIT,fail", "SUBMIT,cancel", "SUBMIT,reject", "SUBMIT,success",
    "STAT,fail", "SUBMIT,cleanup")
  fun `attempt is cleaned throughout the pipeline`(stage: String, mode: String) = runTest(timeout = 30.seconds) {
    val work = dir.resolve("work")
    val entered = CompletableDeferred<Unit>()
    val finished = CompletableDeferred<Unit>()
    val failure = IllegalArgumentException("operation failed")
    val spec = ArtifactStorageSpec.Fs(dir.resolve("storage"))
    val artifact = ArtifactReference("artifact", "")
    val task = AgentTask("task", "iteration", 1, Population("test", 1, VersionRange.of("1.0.0")),
      ComputationEngine(ExecutionEngineType.KOTLIN),
      ComputationPolicy(emptyList(), AssignSeparationPolicy(0), Requirements()), artifact, artifact, spec)
    val reports = mutableListOf<AgentAbort>()
    var output: Path? = null

    suspend fun checkpoint(phase: String) {
      assertTrue(Files.exists(requireNotNull(output)))
      if (phase == stage) {
        entered.complete(Unit)
        if (mode == "cancel") awaitCancellation()
        if (mode == "fail") throw failure
      }
    }
    val engines = object : AgentEngineFactory {
      override suspend fun start() {}
      override fun close() {}
      override fun create(type: ExecutionEngineType) = object : AgentEngine {
        override suspend fun federate(ctx: FederateContext) {
          output = Path.of(ctx.output)
          if (stage != "STAT") {
            Files.writeString(output, "result")
            checkpoint("FEDERATE")
          }
        }
      }
    }
    val storage = mockk<ArtifactStorage>(relaxed = true)
    coEvery { storage.download(any(), any(), any()) } coAnswers {
      secondArg<Path>().also { Files.writeString(it, "input") }
    }
    coEvery { storage.upload(any(), any()) } coAnswers { checkpoint("UPLOAD"); artifact }
    val assigner = mockk<AssignerAgentApi>(relaxed = true)
    var assigned = false
    coEvery { assigner.assign(any()) } coAnswers {
      if (!assigned) {
        assigned = true
        AgentAssignment("agent", listOf(task))
      } else {
        finished.complete(Unit)
        awaitCancellation()
      }
    }
    coEvery { assigner.propose(any()) } coAnswers {
      checkpoint("PROPOSE")
      AgentProposalDecision("agent", task.iterationId,
        if (stage == "PROPOSE" && mode == "reject") null else AgentProposalUpload("upload", spec))
    }
    coEvery { assigner.submit(any()) } coAnswers { checkpoint("SUBMIT"); mode != "reject" }
    coEvery { assigner.abort(any()) } coAnswers { reports.addAll(firstArg<AgentAbortBatch>().entries) }
    val datasets = mockk<DatasetStorage>(relaxed = true)
    every { datasets.list() } returns emptyList()
    val history = mockk<TaskHistory>(relaxed = true)
    val ctx = AgentRuntimeContext("test", Version(1, 0, 0), Duration.ofMillis(1), RetentionPolicy(),
      capabilities = Capabilities(system = SystemCapabilities(os = "linux", arch = "amd64"),
        hardware = HardwareCapabilities(cpuCount = 2, memoryMb = 512, gpu = false),
        engine = EngineCapabilities(pytorch = false)))
    mockkStatic(::createArtifactStorage)
    if (mode == "cleanup") {
      mockkObject(TaskResult.Companion)
      every { TaskResult.create(any()) } answers {
        val attempt = Files.createTempDirectory(Files.createDirectories(work), "attempt-")
        mockk<TaskResult> {
          every { warnings } returns emptyList()
          every { warnings = any() } just Runs
          every { directory } returns attempt
          every { path } returns attempt.resolve("output.state")
          every { close() } answers { deleteRecursivelyNoFollow(attempt); throw IllegalStateException("cleanup failed") }
        }
      }
    }
    try {
      every { createArtifactStorage(any()) } returns storage
      val runtime = AgentRuntime(ctx, assigner, TaskExecutor(work, engines), history, datasets, SystemLoadDetectorNoOp())
      try {
        runtime.start()
        if (mode == "cancel") entered.await() else finished.await()
      } finally {
        runtime.stop()
        runtime.close()
      }
    } finally {
      unmockkStatic(::createArtifactStorage)
      if (mode == "cleanup") unmockkObject(TaskResult.Companion)
    }
    Files.list(work).use { assertEquals(0L, it.count()) }
    if (mode == "fail") {
      assertEquals(1, reports.size)
      assertEquals(if (stage == "STAT") ErrorPhase.FEDERATE else ErrorPhase.valueOf(stage), reports.single().phase)
    } else {
      assertTrue(reports.isEmpty(), "Cleanup or cancellation must not add a task failure")
    }
    if (mode == "success" || mode == "cleanup") {
      coVerify(exactly = 1) { history.append(match { it.type == TaskEventType.SUCCESS }) }
    }
  }
}
