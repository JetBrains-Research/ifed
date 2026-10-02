package org.jetbrains.ifed.agent.core

import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorage
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.artifactStorage.factory.createArtifactStorage
import org.jetbrains.ifed.assigner.api.http.AgentTask
import org.jetbrains.ifed.common.types.AssignSeparationPolicy
import org.jetbrains.ifed.common.types.ComputationPolicy
import org.jetbrains.ifed.common.types.Requirements
import org.jetbrains.ifed.engine.api.agent.AgentEngine
import org.jetbrains.ifed.engine.api.agent.AgentEngineFactory
import org.jetbrains.ifed.engine.api.agent.FederateContext
import org.jetbrains.ifed.engine.api.common.ComputationEngine
import org.jetbrains.ifed.engine.api.common.ExecutionEngineType
import org.jetbrains.ifed.population.Population
import org.jetbrains.ifed.population.VersionRange
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*

class TaskExecutorPlanCacheTest {
  @TempDir lateinit var dir: Path

  private fun engines(run: suspend (FederateContext) -> Unit) = object : AgentEngineFactory {
    override suspend fun start() {}
    override fun close() {}
    override fun create(type: ExecutionEngineType) = object : AgentEngine {
      override suspend fun federate(ctx: FederateContext) = run(ctx)
    }
  }

  private fun task(spec: ArtifactStorageSpec, plan: ArtifactReference, state: ArtifactReference) = AgentTask(
    "task", "iteration", 1, Population("test", 1, VersionRange.of("1.0.0")),
    ComputationEngine(ExecutionEngineType.PYTORCH),
    ComputationPolicy(emptyList(), AssignSeparationPolicy(0), Requirements()), plan, state, spec,
  )

  @Test
  fun `executor reuses plans while downloading fresh state and cleaning every attempt`() = runTest {
    val spec = ArtifactStorageSpec.Fs(Files.createDirectories(dir.resolve("storage")))
    val delegate = createArtifactStorage(spec)
    val plan = delegate.write("plan", "original plan".byteInputStream())
    val planDownloads = AtomicInteger()
    val stateDownloads = AtomicInteger()
    val storage = object : ArtifactStorage by delegate {
      override suspend fun download(source: ArtifactReference, target: Path, maxBytes: Long?): Path {
        if (source == plan) planDownloads.incrementAndGet() else stateDownloads.incrementAndGet()
        return delegate.download(source, target, maxBytes)
      }
    }
    val inputs = mutableListOf<String>()
    val engines = engines { ctx ->
      assertEquals("original plan", Files.readString(Path.of(ctx.plan)))
      inputs += Files.readString(Path.of(ctx.input))
      Files.writeString(Path.of(ctx.plan), "modified by engine")
      Files.writeString(Path.of(ctx.output), "result")
    }
    mockkStatic(::createArtifactStorage)
    try {
      every { createArtifactStorage(any()) } returns storage
      TaskExecutor(dir.resolve("work"), engines).use { executor ->
        repeat(20) { iteration ->
          val state = delegate.write("state", "state-$iteration".byteInputStream())
          executor.execute(task(spec, plan, state).copy(iterationNumber = iteration.toLong() + 1)).use { result ->
            assertEquals("result", Files.readString(result.path))
            assertFalse(Files.exists(result.directory.resolve("plan")))
            assertFalse(Files.exists(result.directory.resolve("input.state")))
          }
        }
        Files.list(dir.resolve("work")).use { roots ->
          assertTrue(roots.toList().all { it.fileName.toString().startsWith("plans-") })
        }
      }
    } finally {
      unmockkStatic(::createArtifactStorage)
      delegate.close()
    }
    assertEquals((0..19).map { "state-$it" }, inputs)
    assertEquals(1, planDownloads.get())
    assertEquals(20, stateDownloads.get())
    Files.list(dir.resolve("work")).use { assertEquals(0L, it.count()) }
  }

  @Test
  fun `federation failure and storage close failure still release cache ownership`() = runTest {
    val spec = ArtifactStorageSpec.Fs(Files.createDirectories(dir.resolve("storage")))
    val delegate = createArtifactStorage(spec)
    val plan = delegate.write("plan", "plan".byteInputStream())
    val state = delegate.write("state", "state".byteInputStream())
    val downloads = AtomicInteger()
    val closeFailure = IllegalStateException("storage close failed")
    val executionFailure = IllegalArgumentException("execution failed")
    val storage = object : ArtifactStorage by delegate {
      override suspend fun download(source: ArtifactReference, target: Path, maxBytes: Long?): Path {
        if (source == plan) downloads.incrementAndGet()
        return delegate.download(source, target, maxBytes)
      }
      override fun close() { throw closeFailure }
    }
    var runs = 0
    val engines = engines { ctx ->
      assertEquals("plan", Files.readString(Path.of(ctx.plan)))
      Files.writeString(Path.of(ctx.plan), "modified")
      Files.writeString(Path.of(ctx.output), "output")
      if (++runs == 1) throw executionFailure
    }
    mockkStatic(::createArtifactStorage)
    try {
      every { createArtifactStorage(any()) } returns storage
      val executor = TaskExecutor(dir.resolve("work"), engines)
      try {
        assertSame(executionFailure, assertFailsWith<IllegalArgumentException> {
          executor.execute(task(spec, plan, state))
        })
        executor.execute(task(spec, plan, state)).use {}
        assertEquals(1, downloads.get())
      } finally {
        assertSame(closeFailure, assertFailsWith<IllegalStateException> { executor.close() })
      }
    } finally {
      unmockkStatic(::createArtifactStorage)
      delegate.close()
    }
    Files.list(dir.resolve("work")).use { assertEquals(0L, it.count()) }
  }
}
