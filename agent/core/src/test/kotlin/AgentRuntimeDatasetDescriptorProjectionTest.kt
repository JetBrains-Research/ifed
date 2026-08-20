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
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

// AgentRuntime's caps are private; these are their current values
private const val REPORTED_DATASET_CAP = 48
private const val REPORTED_FIELD_CAP = 5000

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
  @Test
  fun `wide field names are reported, and the byte budget truncates rather than drops`() =
    runTest(timeout = 60.seconds) {
      // the shape that broke: many datasets, each with many long generated field names
      val wideFields = (0 until 400).associate { f -> "field_${"n".repeat(60)}_$f" to "int64" }
      val request = requestFor(
        (0 until 40).map { i -> DatasetMetadata(DatasetIdentity("Ds$i", "v$i"), RetentionPolicy(), wideFields) }
      )

      // a 70-char field name is now reported rather than dropped, but the budget must still keep the
      // whole payload well under the assigner's 4 MB body limit
      assertEquals(40, request.datasets.size, "every dataset must be announced, with or without a schema")
      assertTrue(request.datasets.any { it.truncated }, "the budget must have truncated some of the 40 datasets")
      assertTrue(
        request.datasets.filterNot { it.truncated }.all { it.fields.size == 400 },
        "a described descriptor is never partial",
      )
      assertTrue(request.datasets.all { !it.truncated || it.fields.isEmpty() }, "truncated means no fields")
      val bytes = request.datasets.sumOf { d ->
        d.name.length + d.version.length + 32 + d.fields.entries.sumOf { it.key.length + it.value.length + 8 }
      }
      assertTrue(bytes < 2 * 1024 * 1024, "descriptor payload was $bytes bytes, too close to the 4 MB body limit")
    }

  @Test
  fun `a dataset wider than the field limit is reported without its schema`() =
    runTest(timeout = 60.seconds) {
      val tooManyFields = (0 until REPORTED_FIELD_CAP + 1).associate { f -> "f$f" to "int64" }
      val request = requestFor(
        listOf(
          DatasetMetadata(DatasetIdentity("Narrow", "v1"), RetentionPolicy(), mapOf("x" to "kotlin.Long")),
          DatasetMetadata(DatasetIdentity("Wide", "v1"), RetentionPolicy(), tooManyFields),
        )
      )

      val wide = request.datasets.single { it.name == "Wide" }
      assertTrue(wide.truncated, "an over-limit dataset must be announced as truncated, not dropped")
      assertEquals(emptyMap(), wide.fields)
      val narrow = request.datasets.single { it.name == "Narrow" }
      assertFalse(narrow.truncated, "a dataset within the limits keeps its schema")
      assertEquals(mapOf("x" to "int64"), narrow.fields)
    }

  @Test
  fun `a dataset at the field limit keeps its schema`() =
    runTest(timeout = 60.seconds) {
      val fields = (0 until REPORTED_FIELD_CAP).associate { f -> "f$f" to "int64" }
      val request = requestFor(listOf(DatasetMetadata(DatasetIdentity("Wide", "v1"), RetentionPolicy(), fields)))

      // MAX_REPORTED_BYTES still applies: this many short names fits, which is what makes the field cap reachable
      val wide = request.datasets.single()
      assertFalse(wide.truncated, "a dataset exactly at the field cap is within the limits")
      assertEquals(REPORTED_FIELD_CAP, wide.fields.size)
    }

  // Starts a runtime over [stored] and returns the first task request it issues.
  private suspend fun requestFor(stored: List<DatasetMetadata>): AgentTaskRequest {
    val assigner = mockk<AssignerClient>()
    val datasets = mockk<DatasetStorage>(relaxed = true)
    val assignCalled = CompletableDeferred<AgentTaskRequest>()

    every { datasets.list() } returns stored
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
    return request
  }
}
