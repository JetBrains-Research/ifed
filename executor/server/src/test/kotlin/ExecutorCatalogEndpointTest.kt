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
import org.jetbrains.ifed.executor.api.Catalog
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Integration tests for the GET /executor/v1/catalog endpoint.
 *
 * Rather than spinning up the full ExecutorService (which requires a live Temporal
 * server), this test replicates the route registration and catalog-loading logic
 * from ExecutorService in a lightweight embedded Netty server. The test data
 * (catalog.json) is loaded from the actual classpath resource — the same file that
 * the production service uses — so the test exercises the real catalog contents and
 * the Jackson deserialization path end-to-end.
 *
 * Component boundary tested: HTTP route <-> catalog.json classpath resource.
 */
class ExecutorCatalogEndpointTest {

  private lateinit var server: EmbeddedServer<NettyApplicationEngine, NettyApplicationEngine.Configuration>
  private var serverPort: Int = 0
  private val mapper = jacksonObjectMapper()
    .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)

  @BeforeEach
  fun startServer() {
    // Load catalog from the real classpath resource — same path and parsing as
    // ExecutorService.loadCatalog().
    val catalog = loadCatalogFromClasspath()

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

  private fun loadCatalogFromClasspath(): Catalog {
    val stream = javaClass.getResourceAsStream("/catalog.json")
      ?: error("catalog.json not found on classpath — production and test classpaths are out of sync")
    return stream.use { mapper.readValue(it, Catalog::class.java) }
  }

  private fun serverUrl() = "http://localhost:$serverPort"

  // --- Case 1: GET /executor/v1/catalog returns valid catalog JSON ---

  @Test
  fun `GET executor v1 catalog returns 200 with valid catalog json`() = runBlocking {
    val client = HttpClient(CIO)
    try {
      val response = client.get("${serverUrl()}/executor/v1/catalog")
      assertEquals(HttpStatusCode.OK, response.status)
      val body = response.bodyAsText()
      assertTrue(body.isNotBlank(), "Response body must not be blank")
      // Must parse without error
      val catalog: Catalog = mapper.readValue(body)
      assertNotNull(catalog.pytorch, "pytorch section must be present")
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
      assertTrue(catalog.pytorch.isNotEmpty(), "pytorch section should have at least one package")
      assertTrue(
        catalog.pytorch.containsKey("torch"),
        "pytorch section must contain 'torch'; actual keys: ${catalog.pytorch.keys}",
      )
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
      for ((name, version) in catalog.pytorch) {
        assertTrue(
          version.isNotBlank(),
          "pytorch['$name'] has blank version — catalog.json has a bad entry",
        )
      }
    } finally {
      client.close()
    }
  }

  // --- Case 2: Catalog is consistent across calls ---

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
  fun `GET executor v1 catalog pytorch torch version matches expected catalog value`() = runBlocking {
    // Cross-check that the torch version in the HTTP response matches what is stored
    // in catalog.json directly (i.e., the HTTP layer does not transform the resource).
    val rawCatalog = loadCatalogFromClasspath()
    val client = HttpClient(CIO)
    try {
      val response = client.get("${serverUrl()}/executor/v1/catalog")
      val httpCatalog: Catalog = mapper.readValue(response.bodyAsText())
      assertEquals(
        rawCatalog.pytorch["torch"],
        httpCatalog.pytorch["torch"],
        "torch version from HTTP must match catalog.json",
      )
      assertEquals(
        rawCatalog.pytorch,
        httpCatalog.pytorch,
        "Full pytorch map from HTTP must match catalog.json",
      )
    } finally {
      client.close()
    }
  }
}
