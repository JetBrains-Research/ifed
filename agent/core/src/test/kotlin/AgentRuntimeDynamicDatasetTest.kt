package org.jetbrains.ifed.agent.core

import io.mockk.clearAllMocks
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.assigner.api.http.AgentAssignment
import org.jetbrains.ifed.assigner.api.http.AgentTaskRequest
import org.jetbrains.ifed.assigner.client.AssignerClient
import org.jetbrains.ifed.common.types.Capabilities
import org.jetbrains.ifed.common.types.EngineCapabilities
import org.jetbrains.ifed.common.types.HardwareCapabilities
import org.jetbrains.ifed.common.types.SystemCapabilities
import org.jetbrains.ifed.dataset.api.RetentionPolicy
import org.jetbrains.ifed.dataset.chronicleQueue.ChronicleQueueDatasetStorage
import org.jetbrains.ifed.dataset.chronicleQueue.ChronicleQueueDatasetStorageContext
import org.jetbrains.ifed.population.Version
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Duration
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.days
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

// createRuntime in AgentRuntimeTest is private, so this wires AgentRuntime against a real storage directly
class AgentRuntimeDynamicDatasetTest {

  @TempDir
  lateinit var datastoreDir: Path

  @AfterEach
  fun cleanup() {
    clearAllMocks()
  }

  @Test
  fun `writing a new dynamic dataset makes it visible in the next descriptor projection`() = runTest(timeout = 60.seconds) {
    val assigner = mockk<AssignerClient>()
    val storage = ChronicleQueueDatasetStorage(ChronicleQueueDatasetStorageContext(datastoreDir))

    val beforeAnyWrite = CompletableDeferred<Boolean>()
    val writeDone = CompletableDeferred<Unit>()
    val afterWrite = CompletableDeferred<Boolean>()
    var roundsAfterWrite = 0
    coEvery { assigner.assign(any()) } coAnswers {
      val sawClicks = firstArg<AgentTaskRequest>().datasets.any { it.name == "Clicks" }
      beforeAnyWrite.complete(sawClicks)
      // the first round after the write may have projected before it, so judge the second one
      if (writeDone.isCompleted && ++roundsAfterWrite >= 2) afterWrite.complete(sawClicks)
      AgentAssignment("agent-1", emptyList())
    }

    val ctx = AgentRuntimeContext(
      population = "test-pop",
      version = Version(major = 1, minor = 0, patch = 0),
      retryDelay = Duration.ofMillis(50),
      datasetRetention = RetentionPolicy(),
      capabilities = Capabilities(
        system = SystemCapabilities(os = "linux", arch = "amd64"),
        hardware = HardwareCapabilities(cpuCount = 2, memoryMb = 512, gpu = false),
        engine = EngineCapabilities(pytorch = false),
      ),
    )
    val runtime = AgentRuntime(ctx, assigner, mockk(relaxed = true), mockk(relaxed = true), storage, SystemLoadDetectorNoOp())
    runtime.start()

    assertFalse(beforeAnyWrite.await(), "no dataset exists before anything is written")

    // asserted against storage, not the descriptor projection, which would return its cache either way
    val writer = runtime.dataset("Clicks")
    assertTrue(
      storage.list().none { it.id.name == "Clicks" },
      "the shape and its .meta open on first write, so constructing the writer must not create the dataset",
    )

    writer.write(mapOf("userId" to 1L))
    writeDone.complete(Unit)
    assertTrue(afterWrite.await(), "the write must invalidate the cache so the next projection re-lists and finds it")

    runtime.stop()
    writer.close()
    storage.close()
  }

  @Test
  fun `a per-dataset retention override is merged over the agent-wide policy`() = runTest(timeout = 60.seconds) {
    val storage = ChronicleQueueDatasetStorage(ChronicleQueueDatasetStorageContext(datastoreDir))
    val global = RetentionPolicy(maxSizeBytes = 1_000_000, maxAge = 30.days, maxWriteRpm = 6000)
    val runtime = AgentRuntime(
      contextWith(global), mockk(), mockk(relaxed = true), mockk(relaxed = true), storage, SystemLoadDetectorNoOp()
    )

    runtime.dataset("Clicks", retention = RetentionPolicy(maxAge = 7.days)).use { it.write(mapOf("userId" to 1L)) }

    val stored = storage.list().single { it.id.name == "Clicks" }.retention
    assertEquals(7.days, stored.maxAge, "the supplied field wins")
    assertEquals(1_000_000, stored.maxSizeBytes, "an unset field inherits the agent-wide policy")
    assertEquals(6000, stored.maxWriteRpm, "an unset field inherits the agent-wide policy")
    storage.close()
  }

  @Test
  fun `omitting retention keeps the agent-wide policy`() = runTest(timeout = 60.seconds) {
    val storage = ChronicleQueueDatasetStorage(ChronicleQueueDatasetStorageContext(datastoreDir))
    val global = RetentionPolicy(maxSizeBytes = 1_000_000, maxAge = 30.days, maxWriteRpm = 6000)
    val runtime = AgentRuntime(
      contextWith(global), mockk(), mockk(relaxed = true), mockk(relaxed = true), storage, SystemLoadDetectorNoOp()
    )

    runtime.dataset("Clicks").use { it.write(mapOf("userId" to 1L)) }

    assertEquals(global, storage.list().single { it.id.name == "Clicks" }.retention)
    storage.close()
  }

  private fun contextWith(retention: RetentionPolicy) = AgentRuntimeContext(
    population = "test-pop",
    version = Version(major = 1, minor = 0, patch = 0),
    retryDelay = Duration.ofMillis(50),
    datasetRetention = retention,
    capabilities = Capabilities(
      system = SystemCapabilities(os = "linux", arch = "amd64"),
      hardware = HardwareCapabilities(cpuCount = 2, memoryMb = 512, gpu = false),
      engine = EngineCapabilities(pytorch = false),
    ),
  )
}
