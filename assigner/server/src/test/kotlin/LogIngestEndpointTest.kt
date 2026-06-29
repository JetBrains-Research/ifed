package org.jetbrains.ifed.assigner.service

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import io.ktor.client.*
import io.ktor.client.engine.cio.*
import io.ktor.client.plugins.contentnegotiation.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.serialization.jackson.*
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.netty.NettyApplicationEngine
import io.ktor.server.routing.routing
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.assigner.api.http.*
import org.jetbrains.ifed.common.serialize.durationModule
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance

/**
 * Tests for the POST /assigner/v2/log:ingest route: validation and deserialization. The route is
 * served by an embedded server backed by a no-op [AssignerApi] — no Temporal or GCS, since the
 * ingest path never touches storage and just hands the batch to the logger.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class LogIngestEndpointTest {

  private lateinit var server: EmbeddedServer<NettyApplicationEngine, NettyApplicationEngine.Configuration>
  private var serverPort: Int = 0
  private lateinit var client: HttpClient

  private val stubAssigner = object : AssignerApi {
    override suspend fun ingestLogs(batch: AgentLogBatch) {}
    override suspend fun abort(batch: AgentAbortBatch) {}
    override suspend fun assign(request: AgentTaskRequest): AgentAssignment = error("unused")
    override suspend fun propose(proposal: AgentProposal): AgentProposalDecision = error("unused")
    override suspend fun submit(result: AgentSubmission): Boolean = error("unused")
    override suspend fun resolveDependencies(request: DependencyResolveRequest): DependencyResolveResponse =
      error("unused")

    override suspend fun browse(filter: FleetFilter, local: Boolean): FleetSnapshot = error("unused")
  }

  @BeforeAll
  fun setUp() {
    server = embeddedServer(Netty, port = 0) {
      routing { assignerRoutes(stubAssigner) }
    }.start(wait = false)
    serverPort = runBlocking { server.engine.resolvedConnectors().first().port }
    client = HttpClient(CIO) {
      install(ContentNegotiation) {
        jackson {
          registerKotlinModule()
          registerModule(durationModule)
          configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
        }
      }
    }
  }

  @AfterAll
  fun tearDown() {
    client.close()
    server.stop(gracePeriodMillis = 0, timeoutMillis = 0)
  }

  private fun baseUrl() = "http://localhost:$serverPort"

  private suspend fun postLogBatch(batch: AgentLogBatch): HttpResponse {
    return client.post("${baseUrl()}/assigner/v2/log:ingest") {
      contentType(ContentType.Application.Json)
      setBody(batch)
    }
  }

  @Test
  fun `valid log batch returns 204`() = runTest {
    val batch = AgentLogBatch(
      agentId = "agent-01",
      taskId = "task-abc",
      population = "test/pop",
      iterationId = "iter-1",
      entries = listOf(
        AgentLogEntry(level = "INFO", message = "Training started", loggerName = "TrainingLogger", timestamp = 1000L),
        AgentLogEntry(level = "DEBUG", message = "Batch processed", loggerName = "BatchLogger", timestamp = 2000L),
        AgentLogEntry(level = "WARN", message = "Slow convergence detected", loggerName = null, timestamp = null),
        AgentLogEntry(level = "ERROR", message = "Loss spike at step 100", loggerName = "LossMonitor", timestamp = 3000L),
      )
    )

    val response = postLogBatch(batch)

    assertEquals(HttpStatusCode.NoContent, response.status)
  }

  @Test
  fun `log batch with more than 100 entries returns 400`() = runTest {
    val entries = (1..101).map { i ->
      AgentLogEntry(level = "INFO", message = "Log line $i", loggerName = null, timestamp = null)
    }
    val batch = AgentLogBatch(
      agentId = "agent-02",
      taskId = "task-overflow",
      population = "test/pop",
      iterationId = null,
      entries = entries,
    )

    val response = postLogBatch(batch)

    assertEquals(HttpStatusCode.BadRequest, response.status)
  }

  @Test
  fun `log batch with a message exceeding 10KB returns 400`() = runTest {
    val oversizedMessage = "x".repeat(10241)
    val batch = AgentLogBatch(
      agentId = "agent-03",
      taskId = "task-bigmsg",
      population = "test/pop",
      iterationId = "iter-2",
      entries = listOf(
        AgentLogEntry(level = "INFO", message = oversizedMessage, loggerName = null, timestamp = null),
      )
    )

    val response = postLogBatch(batch)

    assertEquals(HttpStatusCode.BadRequest, response.status)
  }

  @Test
  fun `log batch with empty entries list returns 204`() = runTest {
    val batch = AgentLogBatch(
      agentId = "agent-04",
      taskId = "task-empty",
      population = "test/pop",
      iterationId = null,
      entries = emptyList(),
    )

    val response = postLogBatch(batch)

    assertEquals(HttpStatusCode.NoContent, response.status)
  }

  @Test
  fun `log batch with exactly 100 entries is accepted`() = runTest {
    val entries = (1..100).map { i ->
      AgentLogEntry(level = "INFO", message = "Log line $i", loggerName = null, timestamp = null)
    }
    val batch = AgentLogBatch(
      agentId = "agent-05",
      taskId = "task-boundary",
      population = "test/pop",
      iterationId = null,
      entries = entries,
    )

    val response = postLogBatch(batch)

    assertEquals(HttpStatusCode.NoContent, response.status)
  }

  @Test
  fun `log batch with message exactly 10KB is accepted`() = runTest {
    val exactMessage = "m".repeat(10240)
    val batch = AgentLogBatch(
      agentId = "agent-06",
      taskId = "task-msg-boundary",
      population = "test/pop",
      iterationId = "iter-3",
      entries = listOf(
        AgentLogEntry(level = "DEBUG", message = exactMessage, loggerName = "SizeLogger", timestamp = 5000L),
      )
    )

    val response = postLogBatch(batch)

    assertEquals(HttpStatusCode.NoContent, response.status)
  }

  @Test
  fun `log batch with null optional fields is accepted`() = runTest {
    val batch = AgentLogBatch(
      agentId = "agent-07",
      taskId = "task-nulls",
      population = "test/pop",
      iterationId = null,
      entries = listOf(
        AgentLogEntry(level = "TRACE", message = "Trace event", loggerName = null, timestamp = null),
      )
    )

    val response = postLogBatch(batch)

    assertEquals(HttpStatusCode.NoContent, response.status)
  }

  @Test
  fun `log batch with mixed log levels is accepted`() = runTest {
    val batch = AgentLogBatch(
      agentId = "agent-08",
      taskId = "task-levels",
      population = "test/pop",
      iterationId = "iter-4",
      entries = listOf(
        AgentLogEntry(level = "TRACE", message = "trace msg", loggerName = null, timestamp = null),
        AgentLogEntry(level = "DEBUG", message = "debug msg", loggerName = null, timestamp = null),
        AgentLogEntry(level = "INFO", message = "info msg", loggerName = null, timestamp = null),
        AgentLogEntry(level = "WARN", message = "warn msg", loggerName = null, timestamp = null),
        AgentLogEntry(level = "ERROR", message = "error msg", loggerName = null, timestamp = null),
        AgentLogEntry(level = "UNKNOWN_LEVEL", message = "falls back to info", loggerName = null, timestamp = null),
      )
    )

    val response = postLogBatch(batch)

    assertEquals(HttpStatusCode.NoContent, response.status)
  }

  @Test
  fun `400 response body describes the violation for too many entries`() = runTest {
    val entries = (1..101).map { i ->
      AgentLogEntry(level = "INFO", message = "msg $i", loggerName = null, timestamp = null)
    }
    val batch = AgentLogBatch(
      agentId = "agent-09",
      taskId = "task-err-body",
      population = "test/pop",
      iterationId = null,
      entries = entries,
    )

    val response = postLogBatch(batch)

    assertEquals(HttpStatusCode.BadRequest, response.status)
    val body = response.bodyAsText()
    assert(body.contains("100", ignoreCase = true)) {
      "Expected error body to mention the limit 100, got: $body"
    }
  }

  @Test
  fun `400 response body describes the violation for oversized message`() = runTest {
    val batch = AgentLogBatch(
      agentId = "agent-10",
      taskId = "task-err-msg-body",
      population = "test/pop",
      iterationId = null,
      entries = listOf(
        AgentLogEntry(level = "INFO", message = "x".repeat(10241), loggerName = null, timestamp = null),
      )
    )

    val response = postLogBatch(batch)

    assertEquals(HttpStatusCode.BadRequest, response.status)
    val body = response.bodyAsText()
    assert(body.contains("10KB", ignoreCase = true) || body.contains("10kb", ignoreCase = true) || body.contains("large", ignoreCase = true)) {
      "Expected error body to mention size constraint, got: $body"
    }
  }
}
