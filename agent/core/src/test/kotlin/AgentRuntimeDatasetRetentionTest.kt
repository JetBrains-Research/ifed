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
class AgentRuntimeDatasetRetentionTest {

  @TempDir
  lateinit var datastoreDir: Path

  @AfterEach
  fun cleanup() {
    clearAllMocks()
  }

  @Test
  fun `a per-dataset retention override is merged over the agent-wide policy`() = runTest(timeout = 60.seconds) {
    val storage = ChronicleQueueDatasetStorage(ChronicleQueueDatasetStorageContext(datastoreDir))
    val global = RetentionPolicy(maxSizeBytes = 1_000_000, maxAge = 30.days, maxWriteRpm = 6000)
    val runtime = AgentRuntime(
      contextWith(global), mockk(), mockk(relaxed = true), mockk(relaxed = true), storage, SystemLoadDetectorNoOp()
    )

    runtime.dataset("Clicks", mapOf("userId" to "int64"), RetentionPolicy(maxAge = 7.days)).use { it.write(mapOf("userId" to 1L)) }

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

    runtime.dataset("Clicks", mapOf("userId" to "int64")).use { it.write(mapOf("userId" to 1L)) }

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
