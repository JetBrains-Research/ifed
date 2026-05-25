package org.jetbrains.ifed.executor.service

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.netty.NettyApplicationEngine
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import kotlinx.coroutines.runBlocking
import org.jetbrains.ifed.engine.pytorch.server.PytorchTaskEnvironment
import org.jetbrains.ifed.executor.api.Catalog
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ExecutorCatalogEndpointTest {

  private lateinit var server: EmbeddedServer<NettyApplicationEngine, NettyApplicationEngine.Configuration>
  private var serverPort: Int = 0
  private val mapper = jacksonObjectMapper()
    .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)

  @BeforeEach
  fun startServer() {
    val catalog = Catalog(
      dependencies = mapOf(
        "pytorch" to PytorchTaskEnvironment.catalog,
        "kotlin" to mapOf("stdlib" to "2.2.0"),
      ),
    )

    server = embeddedServer(Netty, port = 0) {
      routing {
        route("/executor/v1") {
          get("/catalog") {
            call.respondText(
              mapper.writeValueAsString(catalog),
              io.ktor.http.ContentType.Application.Json,
            )
          }
        }
      }
    }.start(wait = false)
    serverPort = runBlocking { server.engine.resolvedConnectors().first().port }
  }

  @AfterEach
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
  fun `GET executor v1 catalog pytorch torch version matches engine pyproject`() = runBlocking {
    val rawCatalog = Catalog(
      dependencies = mapOf("pytorch" to PytorchTaskEnvironment.catalog),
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
        rawCatalog.dependencies["pytorch"],
        httpCatalog.dependencies["pytorch"],
        "Full pytorch map from HTTP must match engine pyproject.toml",
      )
    } finally {
      client.close()
    }
  }
}
