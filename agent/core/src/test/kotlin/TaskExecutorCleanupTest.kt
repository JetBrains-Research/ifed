package org.jetbrains.ifed.agent.core

import io.mockk.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorage
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.artifactStorage.factory.createArtifactStorage
import org.jetbrains.ifed.assigner.api.http.AgentTask
import org.jetbrains.ifed.common.types.*
import org.jetbrains.ifed.engine.api.agent.AgentEngine
import org.jetbrains.ifed.engine.api.agent.AgentEngineFactory
import org.jetbrains.ifed.engine.api.agent.FederateContext
import org.jetbrains.ifed.engine.api.common.ExecutionStage
import org.jetbrains.ifed.engine.api.common.FailureReason
import org.jetbrains.ifed.engine.api.common.ComputationEngine
import org.jetbrains.ifed.engine.api.common.ExecutionEngineType
import org.jetbrains.ifed.population.Population
import org.jetbrains.ifed.population.VersionRange
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*

class TaskExecutorCleanupTest {
  @TempDir lateinit var dir: Path

  private fun task(): AgentTask {
    val storage = ArtifactStorageSpec.Fs(Files.createDirectories(dir.resolve("storage")))
    Files.writeString(dir.resolve("storage/input"), "input")
    val artifact = ArtifactReference("input", "")
    return AgentTask("task", "iteration", 1, Population("test", 1, VersionRange.of("1.0.0")),
      ComputationEngine(ExecutionEngineType.KOTLIN),
      ComputationPolicy(emptyList(), AssignSeparationPolicy(0), Requirements()), artifact, artifact, storage)
  }

  private fun executor(run: suspend (FederateContext) -> Unit): TaskExecutor {
    val engines = object : AgentEngineFactory {
      override suspend fun start() {}
      override fun close() {}
      override fun create(type: ExecutionEngineType) = object : AgentEngine {
        override suspend fun federate(ctx: FederateContext) = run(ctx)
      }
    }
    return TaskExecutor(dir.resolve("work"), engines)
  }

  private fun assertEmptyWork() {
    Files.list(dir.resolve("work")).use { assertEquals(0L, it.count()) }
  }

  @Test
  fun `partial output and nested files are removed when federation fails`() = runTest {
    val task = task()
    val external = Files.writeString(dir.resolve("keep"), "keep")
    val failure = IllegalStateException("training failed")
    executor { ctx ->
      val output = Path.of(ctx.output)
      Files.writeString(output, "partial result")
      Files.createDirectories(output.parent.resolve("nested"))
      Files.writeString(output.parent.resolve("nested/scratch"), "scratch")
      Files.createSymbolicLink(output.parent.resolve("external"), external)
      throw failure
    }.use { executor ->
      assertSame(failure, assertFailsWith<IllegalStateException> { executor.execute(task) })
    }
    assertEmptyWork()
    assertEquals("keep", Files.readString(external))
  }

  @Test
  fun `same iteration attempts have distinct directories and explicit result lifetime`() = runTest {
    val task = task()
    executor { Files.writeString(Path.of(it.output), "result") }.use { executor ->
      executor.execute(task).use { first ->
        executor.execute(task).use { second ->
          assertNotEquals(first.directory, second.directory)
          assertTrue(Files.exists(first.path))
          assertTrue(Files.exists(second.path))
          assertFalse(Files.exists(first.directory.resolve("input.state")))
          assertFalse(Files.exists(first.directory.resolve("plan")))
        }
        assertEquals("result", Files.readString(first.path))
      }
    }
    assertEmptyWork()
  }

  @ParameterizedTest
  @EnumSource(value = ExecutionStage::class, names = ["PLAN_DOWNLOAD", "INPUT_STATE_DOWNLOAD"])
  fun `download failure identifies artifact and removes the entire attempt`(stage: ExecutionStage) = runTest {
    val original = task()
    val missing = ArtifactReference("missing", "")
    val task = if (stage == ExecutionStage.PLAN_DOWNLOAD) original.copy(plan = missing) else original.copy(state = missing)
    executor { error("must not federate") }.use { executor ->
      val failure = assertFailsWith<ArtifactTransferFailure> { executor.execute(task) }
      assertEquals(stage, failure.stage)
      assertEquals(FailureReason.ARTIFACT_NOT_FOUND, failure.reason)
      assertEquals(false, failure.context.retriesExhausted)
    }
    assertEmptyWork()
  }

  @Test
  fun `cancelled federation finishes before the directory is deleted`() = runTest {
    val task = task()
    val started = CompletableDeferred<Unit>()
    var stopped = false
    executor { ctx ->
      Files.writeString(Path.of(ctx.output), "partial")
      try {
        started.complete(Unit)
        awaitCancellation()
      } finally {
        assertTrue(Files.exists(Path.of(ctx.output)))
        stopped = true
      }
    }.use { executor ->
      val job = launch { executor.execute(task).use {} }
      started.await()
      job.cancelAndJoin()
    }
    assertTrue(stopped)
    assertEmptyWork()
  }

  @Test
  fun `cancelled downloads finish before attempt cleanup`() = runTest {
    val task = task()
    val started = CompletableDeferred<Unit>()
    var stopped = false
    val storage = mockk<ArtifactStorage>(relaxed = true)
    coEvery { storage.download(any(), any(), any()) } coAnswers {
      val target = secondArg<Path>()
      Files.writeString(target, "partial")
      try {
        started.complete(Unit)
        awaitCancellation()
      } finally {
        assertTrue(Files.exists(target))
        stopped = true
      }
    }
    mockkStatic(::createArtifactStorage)
    try {
      every { createArtifactStorage(any()) } returns storage
      executor { error("must not federate") }.use { executor ->
        val job = launch { executor.execute(task).use {} }
        started.await()
        job.cancelAndJoin()
      }
    } finally {
      unmockkStatic(::createArtifactStorage)
    }
    assertTrue(stopped)
    assertEmptyWork()
  }

  @Test
  fun `cleanup failure is suppressed behind execution failure`() = runTest {
    val task = task()
    val failure = IllegalStateException("training failed")
    val cleanup = IllegalArgumentException("cleanup failed")
    val result = mockk<TaskResult>()
    val attempt = Files.createDirectory(dir.resolve("attempt"))
    every { result.directory } returns attempt
    every { result.path } returns attempt.resolve("output.state")
    every { result.close() } throws cleanup
    mockkObject(TaskResult.Companion)
    try {
      every { TaskResult.create(any()) } returns result
      executor { throw failure }.use { executor ->
        assertSame(failure, assertFailsWith<IllegalStateException> { executor.execute(task) })
      }
    } finally {
      unmockkObject(TaskResult.Companion)
    }
    assertEquals(listOf(cleanup), failure.suppressed.toList())
  }
}
