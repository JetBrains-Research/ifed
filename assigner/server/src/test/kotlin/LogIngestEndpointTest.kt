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
import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.assigner.api.http.AgentLogBatch
import org.jetbrains.ifed.assigner.api.http.AgentLogEntry
import org.jetbrains.ifed.assigner.core.AssignerCoreContext
import org.jetbrains.ifed.assigner.core.DependencyConfig
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.artifactStorage.gcp.server.StorageEmulator
import org.jetbrains.ifed.common.serialize.durationModule
import org.jetbrains.ifed.common.worker.TlsContext
import org.jetbrains.ifed.temporal.server.TemporalServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import java.nio.file.Path
import java.time.Duration

@Testcontainers
@Tag("docker")
class LogIngestEndpointTest {

  companion object {
    private val rootDir: Path = Path.of(requireNotNull(System.getProperty("projectDir")))

    @JvmStatic
    @Container
    val temporal: TemporalServer = TemporalServer(rootDir)

    @JvmStatic
    @Container
    val gcs = StorageEmulator("test-project", "test-bucket-log", rootDir)
  }

  lateinit var server: AssignerService
  lateinit var client: HttpClient

  val tlsContext by lazy {
    TlsContext(
      certPath = rootDir.resolve("temporal/certs/client.pem").toString(),
      keyPath = rootDir.resolve("temporal/certs/client.key").toString(),
      caPath = rootDir.resolve("temporal/certs/ca.cert").toString(),
      required = true
    )
  }

  @BeforeEach
  fun setUp() {
    val storageSpec = ArtifactStorageSpec.Gcs(
      projectId = gcs.projectId,
      endpoint = gcs.endpoint,
      bucketName = gcs.bucketName,
      prefix = "",
    )
    val ctx = AssignerContext(
      temporalEndpoint = temporal.endpoint,
      tls = tlsContext,
      coreContext = AssignerCoreContext(
        longPollTimeout = Duration.ofSeconds(10),
        pollerInterval = Duration.ofMillis(500),
        contributionSizeLimitMb = 100,
        accessTtl = Duration.ofMinutes(15),
      ),
      dependencies = DependencyConfig(storageSpec),
    )
    server = AssignerService(ctx)
    server.start()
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

  @AfterEach
  fun tearDown() {
    client.close()
    server.close()
  }

  private suspend fun baseUrl() = "http://localhost:${server.port()}"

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
