package org.jetbrains.ifed.artifactStorage.factory

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.artifactStorage.api.StorageRetriesExhaustedException
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

@Timeout(15)
class HttpStorageReadTimeoutTest {
  @TempDir lateinit var dir: Path
  private lateinit var server: HttpServer
  private lateinit var storage: HttpStorage
  private val pending = CopyOnWriteArrayList<HttpExchange>()
  private val requests = AtomicInteger()

  @BeforeEach
  fun start() {
    server = HttpServer.create(InetSocketAddress("localhost", 0), 0)
    server.createContext("/healthy") { exchange ->
      exchange.sendResponseHeaders(200, 2)
      exchange.responseBody.use { it.write("ok".toByteArray()) }
    }
    server.start()
    storage = HttpStorage(ArtifactStorageSpec.Http("http://localhost:${server.address.port}"), Duration.ofMillis(250))
  }

  @AfterEach
  fun stop() {
    pending.forEach { it.close() }
    server.stop(0)
  }

  private fun stall(prefix: Boolean, recover: Boolean = false) {
    server.createContext("/stalled") { exchange ->
      if (requests.incrementAndGet() > 1 && recover) {
        exchange.sendResponseHeaders(200, 2)
        exchange.responseBody.use { it.write("ok".toByteArray()) }
      } else {
        exchange.sendResponseHeaders(200, 2)
        if (prefix) {
          exchange.responseBody.write('x'.code)
          exchange.responseBody.flush()
        }
        pending.add(exchange)
      }
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = [false, true])
  fun `stalled reads time out before or after the first byte`(prefix: Boolean) = runBlocking<Unit> {
    stall(prefix)
    storage.read(ArtifactReference("stalled", "")).use { input ->
      if (prefix) assertEquals('x'.code, input.read())
      val error = assertThrows<HttpStorageException> { input.read(ByteArray(16)) }
      assertInstanceOf(SocketTimeoutException::class.java, error.cause)
      assertTrue(error.transient)
      assertInstanceOf(SocketTimeoutException::class.java, assertThrows<HttpStorageException> { input.read() }.cause)
    }
    assertEquals(1, requests.get())
  }

  @Test
  fun `skipping body data is also bounded`() = runBlocking<Unit> {
    stall(false)
    storage.read(ArtifactReference("stalled", "")).use { input ->
      val error = assertThrows<HttpStorageException> { input.skip(1) }
      assertInstanceOf(SocketTimeoutException::class.java, error.cause)
    }
  }

  @Test
  fun `timeout retries from byte zero and a recovered download succeeds`() = runBlocking<Unit> {
    stall(prefix = true, recover = true)
    val target = dir.resolve("result")
    storage.download(ArtifactReference("stalled", ""), target)
    assertEquals("ok", Files.readString(target))
    assertEquals(2, requests.get())
  }

  @ParameterizedTest
  @ValueSource(booleans = [false, true])
  fun `persistent stalls exhaust download retries clean partial output and allow next download`(checksummed: Boolean) = runBlocking<Unit> {
    stall(true)
    val target = dir.resolve("result")
    val downloader = if (checksummed) ChecksumAwareStorage(storage) else storage
    val ref = ArtifactReference("stalled", if (checksummed) "0".repeat(64) else "")
    val error = assertThrows<StorageRetriesExhaustedException> {
      downloader.download(ref, target)
    }
    assertInstanceOf(HttpStorageException::class.java, error.cause)
    assertInstanceOf(SocketTimeoutException::class.java, error.cause!!.cause)
    if (checksummed) assertTrue(error.cause!!.suppressed.any { it is ChecksumMismatchException })
    assertEquals(3, requests.get())
    assertFalse(Files.exists(target))
    storage.download(ArtifactReference("healthy", ""), target)
    assertEquals("ok", Files.readString(target))
  }

  @Test
  fun `time between successful reads does not expire a download`() = runBlocking<Unit> {
    stall(true)
    storage.read(ArtifactReference("stalled", "")).use { input ->
      assertEquals('x'.code, input.read())
      Thread.sleep(600)
      val response = pending.single()
      response.responseBody.use { it.write('y'.code) }
      assertEquals('y'.code, input.read())
      assertEquals(-1, input.read())
    }
  }
}
