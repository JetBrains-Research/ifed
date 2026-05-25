package org.jetbrains.ifed.executor.client

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.ktor.server.application.*
import io.ktor.server.engine.*
import io.ktor.server.netty.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.coroutines.runBlocking
import org.jetbrains.ifed.executor.api.Catalog
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class ExecutorClientTest {

  private lateinit var server: EmbeddedServer<NettyApplicationEngine, NettyApplicationEngine.Configuration>
  private var serverPort: Int = 0

  // Handler is replaced per test so each test can define its own response.
  private var handler: suspend ApplicationCall.() -> Unit = {
    respondText("", io.ktor.http.ContentType.Application.Json)
  }

  @BeforeEach
  fun startServer() {
    server = embeddedServer(Netty, port = 0) {
      routing {
        get("/executor/v1/catalog") {
          call.handler()
        }
      }
    }.start(wait = false)
    serverPort = runBlocking { server.engine.resolvedConnectors().first().port }
  }

  @AfterEach
  fun stopServer() {
    server.stop(gracePeriodMillis = 0, timeoutMillis = 0)
  }

  private fun serverUrl(): String = "http://localhost:$serverPort"

  private fun catalogJson(catalog: Catalog): String = jacksonObjectMapper().writeValueAsString(catalog)

  private fun fetchCatalog(serverUrl: String): Catalog = runBlocking {
    ExecutorClient(serverUrl).use { it.catalog() }
  }

  // --- Happy path ---

  @Test
  fun `fetch returns parsed catalog when server responds with valid catalog json`() {
    val expected = Catalog(
      dependencies = mapOf(
        "pytorch" to mapOf("torch" to "2.11.0", "safetensors" to "0.7.0"),
        "kotlin" to mapOf("stdlib" to "2.2.0"),
      ),
    )
    handler = {
      respondText(catalogJson(expected), io.ktor.http.ContentType.Application.Json)
    }
    val result = fetchCatalog(serverUrl())
    assertEquals(expected.dependencies, result.dependencies)
  }

  @Test
  fun `fetch returns catalog with empty pytorch section`() {
    val expected = Catalog(
      dependencies = mapOf("pytorch" to emptyMap()),
    )
    handler = {
      respondText(catalogJson(expected), io.ktor.http.ContentType.Application.Json)
    }
    val result = fetchCatalog(serverUrl())
    assertTrue(result.dependencies["pytorch"].orEmpty().isEmpty())
  }

  // --- HTTP error responses ---

  @Test
  fun `fetch throws CatalogFetchException when server returns 404`() {
    handler = {
      respondText("not found", status = io.ktor.http.HttpStatusCode.NotFound)
    }
    val ex = assertFailsWith<ExecutorClientException> {
      fetchCatalog(serverUrl())
    }
    assertTrue(
      ex.message?.contains(serverUrl()) == true,
      "Exception message should contain the server URL, got: ${ex.message}",
    )
    assertTrue(
      ex.message?.contains("404") == true,
      "Exception message should contain the status code 404, got: ${ex.message}",
    )
  }

  @Test
  fun `fetch throws CatalogFetchException when server returns 500`() {
    handler = {
      respondText("server error", status = io.ktor.http.HttpStatusCode.InternalServerError)
    }
    val ex = assertFailsWith<ExecutorClientException> {
      fetchCatalog(serverUrl())
    }
    assertTrue(
      ex.message?.contains(serverUrl()) == true,
      "Exception message should contain the server URL, got: ${ex.message}",
    )
    assertTrue(
      ex.message?.contains("500") == true,
      "Exception message should contain the status code 500, got: ${ex.message}",
    )
  }

  // --- Malformed JSON ---

  @Test
  fun `fetch throws CatalogFetchException when server returns malformed json with 200 status`() {
    handler = {
      respondText("{this is not json}", io.ktor.http.ContentType.Application.Json)
    }
    val ex = assertFailsWith<ExecutorClientException> {
      fetchCatalog(serverUrl())
    }
    assertTrue(
      ex.message?.contains(serverUrl()) == true,
      "Exception message should contain the server URL, got: ${ex.message}",
    )
  }

  // --- Connection failure ---

  @Test
  fun `fetch throws CatalogFetchException when server is not reachable`() {
    // Use a port where no server is listening; the server is started on a different port
    // so we purposefully use an arbitrary closed port
    val unreachableUrl = "http://localhost:1"
    val ex = assertFailsWith<ExecutorClientException> {
      fetchCatalog(unreachableUrl)
    }
    assertTrue(
      ex.message?.contains(unreachableUrl) == true,
      "Exception message should contain the unreachable URL, got: ${ex.message}",
    )
  }
}
