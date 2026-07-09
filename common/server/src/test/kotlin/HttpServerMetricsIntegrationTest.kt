package org.jetbrains.ifed.common.server

import io.ktor.server.application.*
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.coroutines.runBlocking
import org.jetbrains.ifed.common.metrics.AppMetrics
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.UUID

// Real Netty server + real HTTP requests against createServer's /metrics wiring (HttpServer.kt + AppMetrics.kt).
class HttpServerMetricsIntegrationTest {

    companion object {
        @JvmStatic
        @BeforeAll
        fun initMetrics() {
            AppMetrics.init("http-server-metrics-test")
        }
    }

    private val httpClient: HttpClient = HttpClient.newHttpClient()
    private var currentServer: EmbeddedServer<*, *>? = null

    @AfterEach
    fun stopServer() {
        currentServer?.stop(gracePeriodMillis = 100, timeoutMillis = 1_000)
        currentServer = null
    }

    private fun startServer(
        metrics: Boolean = true,
        routes: Application.() -> Unit = {},
    ): Int {
        val server = createServer(port = 0, metrics = metrics, routes = routes)
        server.start(wait = false)
        currentServer = server
        return runBlocking { server.engine.resolvedConnectors().first().port }
    }

    private fun get(port: Int, path: String): HttpResponse<String> {
        val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path")).GET().build()
        return httpClient.send(request, HttpResponse.BodyHandlers.ofString())
    }

    @Test
    fun `GET metrics returns 200 with valid prometheus exposition body`() {
        val port = startServer()

        val response = get(port, "/metrics")
        assertEquals(200, response.statusCode())

        val contentType = response.headers().firstValue("Content-Type").orElse("")
        assertTrue(contentType.startsWith("text/plain; version=0.0.4"), "Content-Type was: $contentType")

        val body = response.body()
        assertTrue(body.isNotBlank(), "Prometheus exposition body must not be blank")
        assertTrue(body.lines().any { it.startsWith("# HELP") }, "Body must contain at least one HELP line")
        assertTrue(body.lines().any { it.startsWith("# TYPE") }, "Body must contain at least one TYPE line")
    }

    @Test
    fun `metrics endpoint exposes JVM binder metrics via shared appRegistry`() {
        val port = startServer()

        val body = get(port, "/metrics").body()
        assertTrue(body.contains("jvm_memory_used_bytes"), "Expected jvm_memory_used_bytes from JvmMemoryMetrics binder")
        assertTrue(body.contains("jvm_threads_live_threads"), "Expected jvm_threads_live_threads from JvmThreadMetrics binder")
    }

    @Test
    fun `HTTP RED metrics are tagged with the templated route not the raw request path`() {
        val port = startServer(routes = {
            routing {
                get("/things/{id}") { call.respondText("ok") }
            }
        })

        get(port, "/things/111")
        get(port, "/things/222")
        get(port, "/things/333")

        val body = get(port, "/metrics").body()
        assertTrue(body.contains("ktor_http_server_requests_seconds"), "Expected the HTTP RED family in the exposition")
        assertTrue(body.contains("route=\"/things/{id}\""), "Expected the templated route label")
        assertFalse(body.contains("route=\"/things/111\""), "Raw request path must not leak as a route label")
    }

    @Test
    fun `unregistered path does not leak into route label cardinality`() {
        val port = startServer()
        val unregisteredPath = "/definitely-not-registered-${UUID.randomUUID()}"

        val notFound = get(port, unregisteredPath)
        assertEquals(404, notFound.statusCode())

        val body = get(port, "/metrics").body()
        assertFalse(body.contains("route=\"$unregisteredPath\""), "Raw unregistered path must not become a route label")
        assertTrue(body.contains("route=\"n/a\""), "Unmatched routes must collapse to the bounded n/a label")
    }

    @Test
    fun `self-scrape routes are excluded from route series`() {
        val port = startServer()

        get(port, "/")
        get(port, "/metrics")
        get(port, "/")

        val body = get(port, "/metrics").body()
        assertFalse(body.contains("route=\"/metrics\""), "/metrics must not appear as a route series (self-scrape)")
        assertFalse(body.contains("route=\"/\""), "/ must not appear as a route series (self-scrape)")
    }

    @Test
    fun `metrics endpoint is absent when no meterRegistry is supplied`() {
        val port = startServer(metrics = false)

        val response = get(port, "/metrics")
        assertEquals(404, response.statusCode())
    }
}
