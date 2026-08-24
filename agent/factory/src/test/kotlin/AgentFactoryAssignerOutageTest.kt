package org.jetbrains.ifed.agent.factory

import kotlinx.coroutines.runBlocking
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
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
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
}
