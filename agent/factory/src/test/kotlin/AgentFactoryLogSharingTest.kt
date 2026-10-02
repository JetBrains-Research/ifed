package org.jetbrains.ifed.agent.factory

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.Level
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.ifed.agent.core.LogbackRemoteAppender
import org.jetbrains.ifed.agent.core.RemoteLogSink
import org.jetbrains.ifed.assigner.api.http.AgentAbortBatch
import org.jetbrains.ifed.assigner.api.http.AgentLogBatch
import org.jetbrains.ifed.assigner.api.http.AgentProposal
import org.jetbrains.ifed.assigner.api.http.AgentSubmission
import org.jetbrains.ifed.assigner.api.http.AgentTaskRequest
import org.jetbrains.ifed.assigner.api.http.AssignerAgentApi
import org.jetbrains.ifed.assigner.api.http.DependencyResolveRequest
import org.jetbrains.ifed.assigner.client.AssignerUnavailableException
import org.jetbrains.ifed.population.Version
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.slf4j.LoggerFactory
import org.slf4j.MDC
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.assertFalse
import kotlin.time.Duration.Companion.seconds

/** Startup is the one window an operator cannot reach on a fleet host, so its logs must be shared too. */
class AgentFactoryLogSharingTest {

  private val batches = CopyOnWriteArrayList<AgentLogBatch>()

  /** Down for dependency resolution, up for log ingest: the outage is what startup has to report. */
  private val assigner = object : AssignerAgentApi {
    override suspend fun assign(request: AgentTaskRequest) = throw outage()
    override suspend fun propose(proposal: AgentProposal) = throw outage()
    override suspend fun submit(result: AgentSubmission) = throw outage()
    override suspend fun abort(batch: AgentAbortBatch) = throw outage()
    override suspend fun resolveDependencies(request: DependencyResolveRequest): Nothing = throw outage()

    override suspend fun ingestLogs(batch: AgentLogBatch) {
      batches.add(batch)
    }

    private fun outage() = AssignerUnavailableException(5, IOException("nodename nor servname provided"))
  }

  private fun config(cacheDir: Path) = AgentConfig(
    serverEndpoint = "http://127.0.0.1:1",
    population = "/test",
    version = Version(1, 0, 0),
    cacheDir = cacheDir,
    serverOverride = assigner,
    shareLog = true,
  )

  private fun root() = LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME) as Logger

  private fun installedAppenders() =
    root().iteratorForAppenders().asSequence().filterIsInstance<LogbackRemoteAppender>().toList()

  private val ifedLogger = LoggerFactory.getLogger("org.jetbrains.ifed") as Logger
  private val previousLevel = ifedLogger.level

  @AfterEach
  fun tearDown() {
    MDC.clear()
    installedAppenders().forEach {
      it.stop()
      root().detachAppender(it)
    }
    ifedLogger.level = previousLevel
  }

  @Test
  fun `logs from agent creation reach the assigner`(@TempDir tempDir: Path) {
    val agent = runBlocking { AgentFactory.create(config(tempDir.resolve("cache"))) }
    try {
      val shared = runBlocking {
        withTimeoutOrNull(15.seconds) {
          while (batches.none { it.taskId == RemoteLogSink.STAGE_BOOTSTRAP }) delay(100)
          batches.filter { it.taskId == RemoteLogSink.STAGE_BOOTSTRAP }
        }
      }
      assertTrue(shared != null, "no startup log batch was shared: ${batches.map { it.taskId }}")
      assertEquals(setOf("/test"), shared.map { it.population }.toSet())
      val loggers = shared.flatMap { batch -> batch.entries.map { it.loggerName } }
      assertTrue(
        AgentFactory::class.java.name in loggers,
        "the assigner outage was never reported to the server: $loggers",
      )
    } finally {
      agent.close()
    }
    assertTrue(installedAppenders().isEmpty())
  }

  @Test
  fun `closing and recreating an agent releases its log sharing`(@TempDir tempDir: Path) {
    ifedLogger.level = Level.INFO
    repeat(3) { generation ->
      val agent = runBlocking {
        AgentFactory.create(config(tempDir.resolve("cache")).copy(shareLogLevel = "DEBUG"))
      }
      val appender = installedAppenders().single()
      try {
        assertEquals(Level.DEBUG, ifedLogger.level)
        MDC.put(RemoteLogSink.MDC_STAGE, RemoteLogSink.STAGE_BOOTSTRAP)
        ifedLogger.debug("generation-$generation")
      } finally {
        MDC.clear()
        agent.close()
      }
      assertTrue(installedAppenders().isEmpty())
      assertFalse(appender.isStarted)
      assertEquals(Level.INFO, ifedLogger.level)
    }
    val entries = batches.flatMap { it.entries }.map { it.message }.filter { it.startsWith("generation-") }
    assertEquals(listOf("generation-0", "generation-1", "generation-2"), entries)
  }

  @Test
  fun `a failed creation leaves no appender behind`(@TempDir tempDir: Path) {
    val cacheDir = tempDir.resolve("cache")
    // create() needs a directory here, so the failure lands after log sharing is installed.
    Files.createDirectories(cacheDir)
    Files.createFile(cacheDir.resolve("worker-logs"))

    ifedLogger.level = Level.INFO
    assertThrows<Exception> { runBlocking { AgentFactory.create(config(cacheDir).copy(shareLogLevel = "DEBUG")) } }

    assertEquals(emptyList(), installedAppenders(), "log sharing survived a failed create()")
    assertEquals(Level.INFO, ifedLogger.level)
  }
}
