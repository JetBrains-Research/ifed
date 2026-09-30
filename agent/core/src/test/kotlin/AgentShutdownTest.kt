package org.jetbrains.ifed.agent.core

import io.mockk.*
import kotlinx.coroutines.*
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorage
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.dataset.api.DatasetStorage
import org.jetbrains.ifed.engine.api.agent.AgentEngineFactory
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.*

class AgentShutdownTest {
  @TempDir lateinit var dir: Path

  @Suppress("UNCHECKED_CAST")
  private fun cache(owner: Any, name: String): MutableMap<ArtifactStorageSpec, ArtifactStorage> =
    owner.javaClass.getDeclaredField(name).let {
      it.isAccessible = true
      it.get(owner) as MutableMap<ArtifactStorageSpec, ArtifactStorage>
    }

  @Test
  fun `storage acquired while stopping is included in shutdown`() {
    val storage = mockk<ArtifactStorage>(relaxed = true)
    val runtime = AgentRuntime(mockk(relaxed = true), mockk(relaxed = true), TaskExecutor(dir, mockk(relaxed = true)),
      mockk(relaxed = true), mockk(relaxed = true), SystemLoadDetectorNoOp())
    val background = AgentRuntime::class.java.getDeclaredField("bg").let {
      it.isAccessible = true
      it.get(runtime) as CoroutineScope
    }
    background.launch(start = CoroutineStart.UNDISPATCHED) {
      try { awaitCancellation() }
      finally { cache(runtime, "submitStorageCache")[ArtifactStorageSpec.Fs(dir)] = storage }
    }
    runtime.close()
    verify(exactly = 1) { storage.close() }
    assertTrue(cache(runtime, "submitStorageCache").isEmpty())
  }

  @Test
  fun `storage failure still closes engines and remains retryable`() {
    val engines = mockk<AgentEngineFactory>(relaxed = true)
    val executor = TaskExecutor(dir, engines)
    val failed = mockk<ArtifactStorage>(relaxed = true)
    val healthy = mockk<ArtifactStorage>(relaxed = true)
    val failure = IllegalStateException("storage close failed")
    every { failed.close() } throws failure
    val cached = cache(executor, "storageCache")
    cached[ArtifactStorageSpec.Fs(dir.resolve("failed"))] = failed
    cached[ArtifactStorageSpec.Fs(dir.resolve("healthy"))] = healthy
    assertSame(failure, assertFailsWith<IllegalStateException> { executor.close() })
    verify(exactly = 1) { engines.close(); healthy.close(); failed.close() }
    assertEquals(listOf(failed), cached.values.toList())
    every { failed.close() } just Runs
    executor.close()
    assertTrue(cached.isEmpty())
    verify(exactly = 1) { healthy.close() }
    verify(exactly = 2) { failed.close(); engines.close() }
  }

  @Test
  fun `agent shutdown closes log sharing after other resources even when cleanup fails`() {
    val engines = mockk<AgentEngineFactory>(relaxed = true)
    val history = mockk<TaskHistory>(relaxed = true)
    val datasets = mockk<DatasetStorage>(relaxed = true)
    val storage = mockk<ArtifactStorage>(relaxed = true)
    val logSharing = mockk<AutoCloseable>(relaxed = true)
    val storageFailure = IllegalStateException("storage failure")
    val historyFailure = IllegalArgumentException("history failure")
    val engineFailure = IllegalStateException("engine failure")
    val logFailure = IllegalStateException("log sharing failure")
    every { storage.close() } throws storageFailure
    every { history.close() } throws historyFailure
    every { engines.close() } throws engineFailure
    every { logSharing.close() } throws logFailure
    val runtime = AgentRuntime(mockk(relaxed = true), mockk(relaxed = true), TaskExecutor(dir, engines),
      history, datasets, SystemLoadDetectorNoOp(), logSharing = logSharing)
    cache(runtime, "submitStorageCache")[ArtifactStorageSpec.Fs(dir)] = storage
    val thrown = assertFailsWith<IllegalStateException> { runtime.close() }
    assertSame(storageFailure, thrown)
    assertEquals(listOf(historyFailure, engineFailure, logFailure), thrown.suppressed.toList())
    verifyOrder { storage.close(); history.close(); engines.close(); datasets.close(); logSharing.close() }
    every { storage.close() } just Runs
    every { history.close() } just Runs
    every { engines.close() } just Runs
    every { logSharing.close() } just Runs
    runtime.close()
    assertTrue(cache(runtime, "submitStorageCache").isEmpty())
  }
}
