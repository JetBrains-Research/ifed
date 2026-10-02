package org.jetbrains.ifed.agent.factory

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import org.jetbrains.ifed.agent.core.DependencyResolutionException
import org.jetbrains.ifed.agent.core.DependencyFailureReason
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.factory.createArtifactStorage
import org.jetbrains.ifed.assigner.api.http.DependencyResolveResponse
import java.nio.file.Files
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.seconds
import org.jetbrains.ifed.assigner.api.http.AgentAbortBatch
import org.jetbrains.ifed.assigner.api.http.AgentLogBatch
import org.jetbrains.ifed.assigner.api.http.AgentProposal
import org.jetbrains.ifed.assigner.api.http.AgentSubmission
import org.jetbrains.ifed.assigner.api.http.AgentTaskRequest
import org.jetbrains.ifed.assigner.api.http.AssignerAgentApi
import org.jetbrains.ifed.assigner.api.http.DependencyResolveRequest
import org.jetbrains.ifed.assigner.client.AssignerUnavailableException
import org.jetbrains.ifed.dataset.api.DatasetIdentity
import org.jetbrains.ifed.dataset.chronicleQueue.ChronicleQueueDatasetStorage
import org.jetbrains.ifed.dataset.chronicleQueue.ChronicleQueueDatasetStorageContext
import org.jetbrains.ifed.population.Version
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.jetbrains.ifed.engine.api.common.ExecutionEngineType
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.io.path.exists
import kotlin.test.assertFalse
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** An assigner that is down: every call fails the way the client reports an exhausted retry budget. */
private class OfflineAssigner : AssignerAgentApi {
  val resolveAttempts = AtomicInteger()

  override suspend fun assign(request: AgentTaskRequest) = throw outage()
  override suspend fun propose(proposal: AgentProposal) = throw outage()
  override suspend fun submit(result: AgentSubmission) = throw outage()
  override suspend fun ingestLogs(batch: AgentLogBatch) = throw outage()
  override suspend fun abort(batch: AgentAbortBatch) = throw outage()

  override suspend fun resolveDependencies(request: DependencyResolveRequest): Nothing {
    resolveAttempts.incrementAndGet()
    throw outage()
  }

  private fun outage() = AssignerUnavailableException(5, IOException("nodename nor servname provided"))
}

/**
 * The assigner only supplies the dependency manifest the engines need. Collection is local, so an outage
 * must leave the agent usable rather than fail its creation.
 */
class AgentFactoryAssignerOutageTest {

  private fun config(cacheDir: Path, assigner: AssignerAgentApi) = AgentConfig(
    serverEndpoint = "http://127.0.0.1:1",
    population = "/test",
    version = Version(1, 0, 0),
    cacheDir = cacheDir,
    serverOverride = assigner,
  )

  @Test
  fun `an unreachable assigner still yields an agent whose datasets collect`(@TempDir tempDir: Path) {
    val cacheDir = tempDir.resolve("cache")
    val assigner = OfflineAssigner()

    val agent = runBlocking { AgentFactory.create(config(cacheDir, assigner)) }
    try {
      assertTrue(assigner.resolveAttempts.get() > 0, "the manifest request was never attempted")
      // Nothing proved an engine, so no task can be accepted - but that is all the outage costs.
      assertEquals(emptySet(), agent.status().engines)
      runBlocking {
        agent.dataset("Clicks", mapOf("userId" to "int64")).use { it.write(mapOf("userId" to 7L)) }
      }
    } finally {
      agent.close()
    }

    val storage = ChronicleQueueDatasetStorage(
      ChronicleQueueDatasetStorageContext(datastoreDir = cacheDir.resolve("datastore"))
    )
    storage.use {
      val clicks = it.list().singleOrNull { meta -> meta.id.name == "Clicks" }
      assertTrue(clicks != null, "the dataset was not written: ${it.list().map { meta -> meta.id }}")
      val record = it.openToRead(DatasetIdentity("Clicks", clicks.id.version)).use { reader ->
        runBlocking { reader.iterate().single() }
      }
      assertEquals(7L, record.fields["userId"])
    }
  }
  @Test
  fun `an artifact outage keeps collection working and schedules another bootstrap`(@TempDir temp: Path) = runBlocking {
    val storage = ArtifactStorageSpec.Fs(Files.createDirectories(temp.resolve("storage")))
    val attempts = AtomicInteger()
    val assigner = object : AssignerAgentApi by OfflineAssigner() {
      override suspend fun resolveDependencies(request: DependencyResolveRequest): DependencyResolveResponse {
        attempts.incrementAndGet()
        return DependencyResolveResponse(storage, mapOf("pytorch-agent-bridge" to ArtifactReference("missing", "0".repeat(64))))
      }
    }
    val agent = AgentFactory.create(config(temp.resolve("cache"), assigner))
    try {
      assertEquals(emptySet(), agent.status().engines)
      agent.dataset("Clicks", mapOf("userId" to "int64")).use { it.write(mapOf("userId" to 7L)) }
      agent.start()
      withTimeout(10.seconds) { while (attempts.get() < 2) delay(10) }
      assertEquals(emptySet(), agent.status().engines)
    } finally {
      agent.close()
    }
  }

  @Test
  fun `invalid dependency package fails creation explicitly`(@TempDir temp: Path) = runBlocking {
    val storage = ArtifactStorageSpec.Fs(Files.createDirectories(temp.resolve("storage")))
    val bad = createArtifactStorage(storage).use { it.write("broken.tar.gz", "invalid archive".byteInputStream()) }
    val assigner = object : AssignerAgentApi by OfflineAssigner() {
      override suspend fun resolveDependencies(request: DependencyResolveRequest) =
        DependencyResolveResponse(storage, mapOf("pytorch-agent-bridge" to bad))
    }
    val error = assertFailsWith<DependencyResolutionException> { AgentFactory.create(config(temp.resolve("cache"), assigner)) }
    assertEquals(DependencyFailureReason.INVALID_PACKAGE, error.reason)
  }

  @Test
  @Tag("sandbox")
  fun `recovered cached bridge passes real worker diagnostics through its pinned view`(@TempDir temp: Path) = runBlocking {
    val cache = temp.resolve("cache")
    val storage = ArtifactStorageSpec.Fs(Files.createDirectories(temp.resolve("storage")))
    val checksum = "0".repeat(64)
    val lastRequest = AtomicReference<AgentTaskRequest>()
    val assigner = object : AssignerAgentApi by OfflineAssigner() {
      override suspend fun assign(request: AgentTaskRequest): Nothing {
        lastRequest.set(request)
        throw IOException("offline")
      }
      override suspend fun resolveDependencies(request: DependencyResolveRequest) =
        DependencyResolveResponse(storage, mapOf("pytorch-agent-bridge" to ArtifactReference("unavailable", checksum)))
    }
    val agent = AgentFactory.create(config(cache, assigner))
    val packageDir = cache.resolve("dependencies-v2/packages/pytorch-agent-bridge/$checksum")
    lateinit var view: Path
    try {
      assertEquals(emptySet(), agent.status().engines)
      val native = Path.of(System.getProperty("pytorch.agent.bridge.path"))
      assertTrue(Files.isDirectory(native), "Native bridge must be built before this test")
      // Seed a completed cache entry to isolate worker loading from archive transfer.
      packageDir.createDirectories()
      Files.list(native).use { files ->
        files.filter { Files.isRegularFile(it) }.forEach { source ->
          val target = packageDir.resolve(source.fileName)
          try { Files.createLink(target, source) } catch (_: IOException) { Files.copy(source, target) }
        }
      }
      packageDir.resolve(".checksum").writeText(checksum)
      agent.start()
      withTimeout(120.seconds) {
        while (agent.status().engines.isEmpty()) delay(50)
      }
      assertEquals(setOf(ExecutionEngineType.KOTLIN, ExecutionEngineType.PYTORCH), agent.status().engines)
      withTimeout(30.seconds) {
        while (lastRequest.get()?.capabilities?.hardware?.sandboxMemoryLimitMb == null) delay(50)
      }
      val hardware = lastRequest.get().capabilities.hardware
      assertEquals(1024, hardware.sandboxMemoryLimitMb)
      assertEquals(64, hardware.sandboxDirectMemoryMb)
      assertEquals(128, hardware.sandboxMaterializationMb)
      assertTrue(hardware.sandboxHeapMb!! in 1..256)
      if (System.getProperty("os.name").startsWith("Mac")) assertEquals(false, hardware.sandboxMemoryLimitEnforced)
      val views = cache.resolve("dependencies-v2/views")
      view = Files.list(views).use { it.toList().single() }
      assertEquals(packageDir.toRealPath(), view.resolve("deps/pytorch-agent-bridge").toRealPath())
    } finally {
      agent.close()
    }
    assertFalse(view.exists())
    assertTrue(packageDir.exists())
  }

}
