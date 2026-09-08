package org.jetbrains.ifed.executor.service

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.jackson.jackson
import io.ktor.server.application.install
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.netty.NettyApplicationEngine
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.routing.routing
import kotlinx.coroutines.runBlocking
import org.jetbrains.ifed.engine.api.common.ExecutionEngineType
import org.jetbrains.ifed.engine.api.server.TaskEnvironment
import org.jetbrains.ifed.engine.api.server.TaskEnvironmentFactory
import org.jetbrains.ifed.executor.api.Catalog
import org.jetbrains.ifed.executor.core.ExecutorCore
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Exercises the real `/executor/v1/catalog` route (`executorCatalogRoutes` → `ExecutorCore.catalog()`)
 * over an embedded server, with a controlled [TaskEnvironmentFactory] supplying the dependency map.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ExecutorCatalogEndpointTest {

  private lateinit var server: EmbeddedServer<NettyApplicationEngine, NettyApplicationEngine.Configuration>
  private var serverPort: Int = 0
  private val mapper = jacksonObjectMapper()
    .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)

  private val envFactory = object : TaskEnvironmentFactory {
    override fun create(engineType: ExecutionEngineType): TaskEnvironment = error("not used")
    override fun dependencies(): Map<String, Map<String, String>> = mapOf(
      "pytorch" to mapOf("python" to "3.13", "torch" to "2.14"),
      "kotlin" to mapOf("stdlib" to "2.2.0"),
    )
  }

  @BeforeAll
  fun startServer() {
    val core = ExecutorCore(envFactory)
    server = embeddedServer(Netty, port = 0) {
      install(ContentNegotiation) { jackson {} }
      routing { executorCatalogRoutes(core) }
    }.start(wait = false)
    serverPort = runBlocking { server.engine.resolvedConnectors().first().port }
  }

  @AfterAll
  fun stopServer() {
    server.stop(gracePeriodMillis = 0, timeoutMillis = 0)
  }

  private fun serverUrl() = "http://localhost:$serverPort"

  @Test
  fun `GET executor v1 catalog returns 200 with valid catalog json`() = runBlocking {
    val client = HttpClient(CIO)
    try {
      val response = client.get("${serverUrl()}/executor/v1/catalog")
      assertEquals(HttpStatusCode.OK, response.status)
      val body = response.bodyAsText()
      assertTrue(body.isNotBlank(), "Response body must not be blank")
      val catalog: Catalog = mapper.readValue(body)
      assertTrue(catalog.dependencies.containsKey("pytorch"), "pytorch section must be present")
    } finally {
      client.close()
    }
  }

  @Test
  fun `GET executor v1 catalog pytorch section is non-empty and contains torch`() = runBlocking {
    val client = HttpClient(CIO)
    try {
      val response = client.get("${serverUrl()}/executor/v1/catalog")
      val catalog: Catalog = mapper.readValue(response.bodyAsText())
      val pytorch = catalog.dependencies["pytorch"].orEmpty()
      assertTrue(pytorch.isNotEmpty(), "pytorch section should have at least one package")
      assertTrue(
        pytorch.containsKey("torch"),
        "pytorch section must contain 'torch'; actual keys: ${pytorch.keys}",
      )
      assertEquals("2.2.0", catalog.dependencies["kotlin"]?.get("stdlib"))
    } finally {
      client.close()
    }
  }

  @Test
  fun `GET executor v1 catalog all pytorch versions are non-blank`() = runBlocking {
    val client = HttpClient(CIO)
    try {
      val response = client.get("${serverUrl()}/executor/v1/catalog")
      val catalog: Catalog = mapper.readValue(response.bodyAsText())
      for ((name, version) in catalog.dependencies["pytorch"].orEmpty()) {
        assertTrue(
          version.isNotBlank(),
          "pytorch['$name'] has blank version",
        )
      }
    } finally {
      client.close()
    }
  }

  @Test
  fun `GET executor v1 catalog returns identical content on repeated calls`() = runBlocking {
    val client = HttpClient(CIO)
    try {
      val url = "${serverUrl()}/executor/v1/catalog"
      val body1 = client.get(url).bodyAsText()
      val body2 = client.get(url).bodyAsText()
      assertEquals(body1, body2, "Catalog response must be identical across calls (static resource)")
    } finally {
      client.close()
    }
  }

  @Test
  fun `GET executor v1 catalog reports the engine python minor`() = runBlocking {
    val client = HttpClient(CIO)
    try {
      val httpCatalog: Catalog = mapper.readValue(
        client.get("${serverUrl()}/executor/v1/catalog").bodyAsText()
      )
      assertEquals(
        "3.13",
        httpCatalog.dependencies["pytorch"]?.get("python"),
        "the interpreter minor is a catalog entry",
      )
    } finally {
      client.close()
    }
  }

  @Test
  fun `GET executor v1 catalog pytorch torch version matches engine pyproject`() = runBlocking {
    val rawCatalog = Catalog(
      dependencies = mapOf("pytorch" to mapOf("python" to "3.13", "torch" to "2.14")),
    )
    val client = HttpClient(CIO)
    try {
      val response = client.get("${serverUrl()}/executor/v1/catalog")
      val httpCatalog: Catalog = mapper.readValue(response.bodyAsText())
      assertEquals(
        rawCatalog.dependencies["pytorch"]?.get("torch"),
        httpCatalog.dependencies["pytorch"]?.get("torch"),
        "torch version from HTTP must match engine pyproject.toml",
      )
      assertEquals(
        rawCatalog.dependencies["pytorch"]?.minus("python"),
        httpCatalog.dependencies["pytorch"]?.minus("python"),
        "Package versions from HTTP must match engine pyproject.toml",
      )
    } finally {
      client.close()
    }
  }
}
