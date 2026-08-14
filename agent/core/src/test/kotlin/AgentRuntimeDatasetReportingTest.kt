package org.jetbrains.ifed.agent.core

import io.mockk.clearAllMocks
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.jetbrains.ifed.assigner.api.http.AgentAssignment
import org.jetbrains.ifed.assigner.api.http.AgentTaskRequest
import org.jetbrains.ifed.assigner.client.AssignerClient
import org.jetbrains.ifed.common.types.Capabilities
import org.jetbrains.ifed.common.types.EngineCapabilities
import org.jetbrains.ifed.common.types.HardwareCapabilities
import org.jetbrains.ifed.common.types.SystemCapabilities
import org.jetbrains.ifed.dataset.api.DatasetMetadata
import org.jetbrains.ifed.dataset.api.DatasetStorage
import org.jetbrains.ifed.dataset.api.RetentionPolicy
import org.jetbrains.ifed.population.Version
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class AgentRuntimeDatasetReportingTest {

  private val throttle = Duration.ofSeconds(1)

  @AfterEach
  fun cleanup() {
    clearAllMocks()
  }

  @Test
  fun `a dataset opened during a long poll is not reported until the poll ends`() = runTest(timeout = 60.seconds) {
    val assigner = mockk<AssignerClient>()
    val datasets = storage()
    val polling = CompletableDeferred<Unit>()
    val requests = CopyOnWriteArrayList<AgentTaskRequest>()

    coEvery { assigner.assign(any()) } coAnswers {
      requests += firstArg<AgentTaskRequest>()
      polling.complete(Unit)
      delay(600_000)
      AgentAssignment("agent-1", emptyList())
    }

    // the production default: reissuing abandons a registration the assigner holds for the whole poll
    val runtime = runtime(assigner, datasets)
    try {
      runtime.start()
      polling.await()
      withContext(Dispatchers.IO) {
        runtime.dataset("Clicks", mapOf("userId" to "int64")).close()
        delay(throttle.toMillis() * 2)
      }

      assertEquals(1, requests.size, "the long poll must run to its natural end")
      assertEquals(emptyList(), requests.single().datasets.map { it.name })
    } finally {
      runtime.stop()
    }
  }

  @Test
  fun `a dataset opened during a long poll reissues the request with the updated list`() =
    runTest(timeout = 60.seconds) {
      val assigner = mockk<AssignerClient>()
      val datasets = storage()
      val polling = CompletableDeferred<Unit>()
      val reported = CompletableDeferred<List<String>>()
      val requests = CopyOnWriteArrayList<AgentTaskRequest>()

      coEvery { assigner.assign(any()) } coAnswers {
        val request = firstArg<AgentTaskRequest>()
        requests += request
        if (request.datasets.isNotEmpty()) reported.complete(request.datasets.map { it.name })
        polling.complete(Unit)
        // the assigner holds an unmatched request for 10 minutes; only a reissue ends this one
        delay(600_000)
        AgentAssignment("agent-1", emptyList())
      }

      val runtime = reissuingRuntime(assigner, datasets)
      try {
        runtime.start()
        polling.await()
        withContext(Dispatchers.IO) { runtime.dataset("Clicks", mapOf("userId" to "int64")).close() }

        assertEquals(listOf("Clicks"), reported.await())
        assertEquals(2, requests.size, "the first request is reissued exactly once")
      } finally {
        runtime.stop()
      }
    }

  @Test
  fun `reopening an already reported dataset does not reissue the request`() = runTest(timeout = 60.seconds) {
    val assigner = mockk<AssignerClient>()
    val datasets = storage()
    val polling = CompletableDeferred<Unit>()
    val requests = CopyOnWriteArrayList<AgentTaskRequest>()

    coEvery { assigner.assign(any()) } coAnswers {
      requests += firstArg<AgentTaskRequest>()
      polling.complete(Unit)
      delay(600_000)
      AgentAssignment("agent-1", emptyList())
    }

    val runtime = reissuingRuntime(assigner, datasets)
    try {
      // the dataset is already on disk and reported by the very first request
      runtime.dataset("Clicks", mapOf("userId" to "int64")).close()
      runtime.start()
      polling.await()
      withContext(Dispatchers.IO) {
        runtime.dataset("Clicks", mapOf("userId" to "int64")).close()
        delay(throttle.toMillis() * 2)
      }

      assertEquals(1, requests.size, "a writer over a known dataset must not cut the long poll short")
      assertEquals(listOf("Clicks"), requests.single().datasets.map { it.name })
    } finally {
      runtime.stop()
    }
  }

  @Test
  fun `a burst of new datasets is reported by at most two reissued requests`() = runTest(timeout = 60.seconds) {
    val assigner = mockk<AssignerClient>()
    val datasets = storage()
    val polling = CompletableDeferred<Unit>()
    val requests = CopyOnWriteArrayList<AgentTaskRequest>()
    val names = listOf("Clicks", "Views", "Errors", "Sales", "Visits")

    coEvery { assigner.assign(any()) } coAnswers {
      requests += firstArg<AgentTaskRequest>()
      polling.complete(Unit)
      delay(600_000)
      AgentAssignment("agent-1", emptyList())
    }

    val runtime = reissuingRuntime(assigner, datasets)
    try {
      runtime.start()
      polling.await()
      withContext(Dispatchers.IO) {
        names.forEach { runtime.dataset(it, mapOf("userId" to "int64")).close() }
        delay(throttle.toMillis() * 3)
      }

      // one reissue for the first dataset, one for everything that landed inside the throttle window
      assertTrue(requests.size <= 3, "5 datasets caused ${requests.size - 1} reissues")
      assertEquals(names.sorted(), requests.last().datasets.map { it.name }.sorted())
    } finally {
      runtime.stop()
    }
  }

  @Test
  fun `reopening a writer in a loop does not scan the datastore per open`() = runTest(timeout = 60.seconds) {
    val assigner = mockk<AssignerClient>()
    val scans = AtomicInteger()
    val datasets = storage(scans)
    val polling = CompletableDeferred<Unit>()
    val requests = CopyOnWriteArrayList<AgentTaskRequest>()

    coEvery { assigner.assign(any()) } coAnswers {
      requests += firstArg<AgentTaskRequest>()
      polling.complete(Unit)
      delay(600_000)
      AgentAssignment("agent-1", emptyList())
    }

    val runtime = reissuingRuntime(assigner, datasets)
    try {
      // already on disk, so none of the opens below changes what the first request reported
      runtime.dataset("Clicks", mapOf("userId" to "int64")).close()
      runtime.start()
      polling.await()
      val before = scans.get()
      val start = System.currentTimeMillis()
      withContext(Dispatchers.IO) {
        repeat(50) { runtime.dataset("Clicks", mapOf("userId" to "int64")).close() }
        delay(throttle.toMillis() * 2)
      }

      // scans follow the throttle window, not the open count: an embedder writing a record per writer
      // must not turn every open into a datastore scan
      val elapsed = System.currentTimeMillis() - start
      val allowed = elapsed / throttle.toMillis() + 3
      val scanned = scans.get() - before
      assertTrue(scanned <= allowed, "50 opens caused $scanned scans in ${elapsed}ms, at most $allowed expected")
      assertEquals(1, requests.size, "a known dataset never reissues the request")
    } finally {
      runtime.stop()
    }
  }

  // a writer publishes its dataset to list() only when openToWrite returns, as .meta does in real storage
  private fun storage(scans: AtomicInteger = AtomicInteger()): DatasetStorage {
    val datasets = mockk<DatasetStorage>(relaxed = true)
    val visible = AtomicReference(emptyList<DatasetMetadata>())
    every { datasets.list() } answers { scans.incrementAndGet(); visible.get() }
    every { datasets.openToWrite(any()) } answers {
      val meta = firstArg<DatasetMetadata>()
      visible.updateAndGet { live -> if (live.any { it.id == meta.id }) live else live + meta }
      mockk(relaxed = true)
    }
    return datasets
  }

  // datasetChangeReissue is left unset, so this runtime carries whatever the production default is
  private fun runtime(assigner: AssignerClient, datasets: DatasetStorage) =
    runtime(assigner, datasets, context())

  private fun reissuingRuntime(assigner: AssignerClient, datasets: DatasetStorage) =
    runtime(assigner, datasets, context().copy(datasetChangeReissue = true))

  private fun runtime(assigner: AssignerClient, datasets: DatasetStorage, ctx: AgentRuntimeContext) =
    AgentRuntime(ctx, assigner, mockk(relaxed = true), mockk(relaxed = true), datasets, SystemLoadDetectorNoOp())

  private fun context() = AgentRuntimeContext(
    population = "test-pop",
    version = Version(major = 1, minor = 0, patch = 0),
    retryDelay = Duration.ofMillis(50),
    datasetChangeThrottle = throttle,
    datasetRetention = RetentionPolicy(),
    capabilities = Capabilities(
      system = SystemCapabilities(os = "linux", arch = "amd64"),
      hardware = HardwareCapabilities(cpuCount = 2, memoryMb = 512, gpu = false),
      engine = EngineCapabilities(pytorch = false),
    ),
  )
}
