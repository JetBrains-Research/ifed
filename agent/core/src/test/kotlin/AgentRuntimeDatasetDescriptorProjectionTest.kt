package org.jetbrains.ifed.agent.core

import io.mockk.clearAllMocks
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.assigner.api.http.AgentAssignment
import org.jetbrains.ifed.assigner.api.http.AgentTaskRequest
import org.jetbrains.ifed.assigner.client.AssignerClient
import org.jetbrains.ifed.common.types.Capabilities
import org.jetbrains.ifed.common.types.EngineCapabilities
import org.jetbrains.ifed.common.types.HardwareCapabilities
import org.jetbrains.ifed.common.types.SystemCapabilities
import org.jetbrains.ifed.dataset.api.DatasetIdentity
import org.jetbrains.ifed.dataset.api.DatasetMetadata
import org.jetbrains.ifed.dataset.api.DatasetStorage
import org.jetbrains.ifed.dataset.api.RetentionPolicy
import org.jetbrains.ifed.population.Version
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.time.Duration
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

// AgentRuntime.MAX_REPORTED_DATASETS is private; 48 is its current value
private const val REPORTED_DATASET_CAP = 48

class AgentRuntimeDatasetDescriptorProjectionTest {

  @AfterEach
  fun cleanup() {
    clearAllMocks()
  }

  @Test
  fun `datastore holding more datasets than the projection cap yields a descriptor list within the cap`() =
    runTest(timeout = 60.seconds) {
      val assigner = mockk<AssignerClient>()
      val datasets = mockk<DatasetStorage>(relaxed = true)
      val assignCalled = CompletableDeferred<AgentTaskRequest>()

      every { datasets.list() } returns (0 until REPORTED_DATASET_CAP + 12).map { i ->
        DatasetMetadata(DatasetIdentity("Ds$i", "v$i"), RetentionPolicy(), mapOf("x" to "kotlin.Double"))
      }
      coEvery { assigner.assign(any()) } coAnswers {
        assignCalled.complete(firstArg<AgentTaskRequest>())
        delay(1000)
        AgentAssignment("agent-1", emptyList())
      }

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
      val runtime =
        AgentRuntime(ctx, assigner, mockk(relaxed = true), mockk(relaxed = true), datasets, SystemLoadDetectorNoOp())
      runtime.start()

      val request = assignCalled.await()
      runtime.stop()

      assertEquals(REPORTED_DATASET_CAP, request.datasets.size)
    }
}
