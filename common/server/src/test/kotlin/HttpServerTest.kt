package org.jetbrains.ifed.common.server

import io.ktor.client.*
import io.ktor.client.engine.cio.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

/**
 * Unit tests for body-size enforcement in [createServer].
 *
 * Each test spins up an embedded Netty server on port 0, talks to it via the Ktor
 * CIO client, and stops the server in `@AfterEach`.
 */
class HttpServerTest {

    companion object {
        private const val LIMIT = 1_000L
    }

    private var currentServer: io.ktor.server.engine.EmbeddedServer<*, *>? = null

    @AfterEach
    fun stopServer() {
        currentServer?.stop(0, 0)
        currentServer = null
    }

    private fun startServer(
        maxBodySizeBytes: Long = LIMIT,
        routes: Application.() -> Unit = echoRoutes(),
    ): Int {
        val server = createServer(
            port = 0,
            maxBodySizeBytes = maxBodySizeBytes,
            routes = routes,
        )
        server.start(wait = false)
        currentServer = server
        return runBlocking { server.engine.resolvedConnectors().first().port }
    }

    private fun echoRoutes(): Application.() -> Unit = {
        routing {
            post("/echo") { call.respondText("ok") }
            post("/bytes") { call.receive<ByteArray>(); call.respondText("ok") }
            post("/json") { call.receive<SimpleDto>(); call.respondText("ok") }
        }
    }

    data class SimpleDto(val value: String = "")

    private fun postWithContentLength(port: Int, path: String, bodySize: Int): HttpResponse = runBlocking {
        HttpClient(CIO).use { client ->
            client.post("http://localhost:$port$path") {
                headers {
                    append(HttpHeaders.ContentLength, bodySize.toString())
                    append(HttpHeaders.ContentType, ContentType.Application.OctetStream.toString())
                }
                setBody(ByteArray(bodySize) { 'A'.code.toByte() })
            }
        }
    }

    private fun postChunked(
        port: Int,
        path: String,
        bodySize: Int,
        contentType: String = ContentType.Application.OctetStream.toString(),
    ): HttpResponse = runBlocking {
        HttpClient(CIO).use { client ->
            client.post("http://localhost:$port$path") {
                headers { append(HttpHeaders.ContentType, contentType) }
                setBody(ByteArray(bodySize) { 'A'.code.toByte() })
            }
        }
    }

    /**
     * Boundary behavior across both enforcement paths (header fast-path and
     * streaming guard) for the three interesting sizes: limit-1, limit, limit+1.
     * Bodies at or below the limit must succeed (200); bodies above must be
     * rejected (413).
     */
    @ParameterizedTest(name = "body={0} chunked={1} -> {2}")
    @CsvSource(
        "999, false, 200",   // header fast-path, below limit
        "1000, false, 200",  // header fast-path, at limit
        "1001, false, 413",  // header fast-path, above limit
        "999, true, 200",    // streaming guard, below limit
        "1000, true, 200",   // streaming guard, at limit
        "1001, true, 413",   // streaming guard, above limit
    )
    fun `body-size enforcement across boundary and encoding`(
        bodySize: Int,
        chunked: Boolean,
        expectedStatus: Int,
    ) {
        val port = startServer()

        val response = if (chunked) postChunked(port, "/echo", bodySize)
                       else postWithContentLength(port, "/echo", bodySize)

        assertEquals(HttpStatusCode.fromValue(expectedStatus), response.status)
        if (expectedStatus == 413) {
            val body = runBlocking { response.bodyAsText() }
            assertTrue(body.isNotBlank(), "413 body must not be blank")
            assertTrue(body.contains("too large", ignoreCase = true), "413 body must mention 'too large'")
        }
    }

    /**
     * `maxBodySizeBytes` overrides must control both the reject and the accept
     * decisions. Small limit rejects a body above it; large limit accepts a body
     * within it.
     */
    @ParameterizedTest(name = "limit={0} body={1} -> {2}")
    @CsvSource(
        "50, 100, 413",
        "10000, 5000, 200",
    )
    fun `maxBodySizeBytes parameter is honored`(
        limit: Long,
        bodySize: Int,
        expectedStatus: Int,
    ) {
        val port = startServer(maxBodySizeBytes = limit)
        val response = postChunked(port, "/echo", bodySize)
        assertEquals(HttpStatusCode.fromValue(expectedStatus), response.status)
    }

    /**
     * Empty body must not trigger the size guard.
     */
    @Test
    fun `empty body does not trigger 413`() {
        val port = startServer()
        val response = postWithContentLength(port, "/echo", bodySize = 0)
        assertEquals(HttpStatusCode.OK, response.status)
    }

    /**
     * Oversized JSON body routed through Ktor's ContentNegotiation must still
     * yield 413. The `PayloadTooLargeException` is wrapped in a `BadRequestException`
     * by the Jackson converter; StatusPages must unwrap and emit 413, not 400.
     */
    @Test
    fun `oversized JSON body returns 413 via ContentNegotiation cause-chain`() {
        val port = startServer()
        val response = postChunked(
            port, "/json", bodySize = 2_000,
            contentType = ContentType.Application.Json.toString(),
        )
        assertEquals(HttpStatusCode.PayloadTooLarge, response.status)
    }

    /**
     * Oversized body routed through `call.receive<ByteArray>()` must yield 413.
     * This path surfaces a raw `Throwable` wrapping the channel-closed cause;
     * StatusPages must unwrap via the generic `Throwable` handler.
     */
    @Test
    fun `oversized raw-bytes body returns 413 via Throwable cause-chain`() {
        val port = startServer()
        val response = postChunked(port, "/bytes", bodySize = 2_000)
        assertEquals(HttpStatusCode.PayloadTooLarge, response.status)
    }

    /**
     * When [createServer] is invoked without overriding `maxBodySizeBytes`, a
     * sub-megabyte body must be accepted. Guards against a regression where
     * the default value drifts smaller.
     */
    @Test
    fun `default limit accepts body well under 1 MB`() {
        val server = createServer(port = 0, routes = echoRoutes())
        server.start(wait = false)
        currentServer = server
        val port = runBlocking { server.engine.resolvedConnectors().first().port }

        val response = postChunked(port, "/echo", bodySize = 512)
        assertEquals(HttpStatusCode.OK, response.status)
    }
}
