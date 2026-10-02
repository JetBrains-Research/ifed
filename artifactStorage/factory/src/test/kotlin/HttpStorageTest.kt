import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.StorageRetriesExhaustedException
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.artifactStorage.factory.HttpStorage
import org.jetbrains.ifed.artifactStorage.factory.HttpStorageException
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.io.InputStream
import org.jetbrains.ifed.artifactStorage.api.LocalArtifactIOException
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import java.io.IOException
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger

class HttpStorageTest {
  @TempDir lateinit var dir: Path

  private lateinit var server: HttpServer
  private var serverPort: Int = 0
  private val storedContent = mutableMapOf<String, ByteArray>()

  @Test
  fun `whole download exhausts three outer attempts of five HTTP requests`() = runTest {
    val count = AtomicInteger()
    server.createContext("/exhaust-download") { exchange ->
      count.incrementAndGet()
      exchange.sendResponseHeaders(503, -1)
      exchange.close()
    }
    val storage = HttpStorage(ArtifactStorageSpec.Http("http://localhost:$serverPort"))
    val target = dir.resolve("partial")
    val failure = assertThrows<StorageRetriesExhaustedException> {
      storage.download(ArtifactReference("exhaust-download", ""), target)
    }
    assertEquals(15, count.get())
    assertEquals(503, (failure.cause!!.cause as HttpStorageException).statusCode)
    assertEquals(false, Files.exists(target))
  }

  @ParameterizedTest
  @CsvSource("403", "404")
  fun `permanent download failure has no retry exhaustion`(status: Int) = runTest {
    val count = AtomicInteger()
    server.createContext("/permanent") { exchange ->
      count.incrementAndGet()
      exchange.sendResponseHeaders(status, -1)
      exchange.close()
    }
    val storage = HttpStorage(ArtifactStorageSpec.Http("http://localhost:$serverPort"))
    val failure = assertThrows<HttpStorageException> {
      storage.download(ArtifactReference("permanent", ""), dir.resolve("partial"))
    }
    assertEquals(status, failure.statusCode)
    assertEquals(1, count.get())
  }

  @Test
  fun `truncated download body retains remote origin and exhausts outer retries`() = runTest {
    val count = AtomicInteger()
    server.createContext("/truncated") { exchange ->
      count.incrementAndGet()
      exchange.sendResponseHeaders(200, 20)
      exchange.responseBody.write(byteArrayOf(1))
      exchange.close()
    }
    val storage = HttpStorage(ArtifactStorageSpec.Http("http://localhost:$serverPort"))
    val target = dir.resolve("partial")
    val failure = assertThrows<StorageRetriesExhaustedException> {
      storage.download(ArtifactReference("truncated", ""), target)
    }
    assertEquals(3, count.get())
    assertEquals(null, (failure.cause as HttpStorageException).statusCode)
    assertEquals(false, Files.exists(target))
  }

  @Test
  fun `connection failure retains remote origin after retries`() = runTest {
    server.stop(0)
    val storage = HttpStorage(ArtifactStorageSpec.Http("http://localhost:$serverPort"))
    val failure = assertThrows<StorageRetriesExhaustedException> {
      storage.read(ArtifactReference("missing", ""))
    }
    assertEquals(null, (failure.cause as HttpStorageException).statusCode)
  }

  @Test
  fun `upload source IO failure is local while cancellation passes through`() = runTest {
    val storage = HttpStorage(ArtifactStorageSpec.Http("http://localhost:$serverPort"))
    val failure = assertThrows<LocalArtifactIOException> {
      storage.write("result", object : InputStream() { override fun read(): Int = throw IOException("private") })
    }
    assertEquals("private", failure.cause!!.message)
    assertThrows<LocalArtifactIOException> { storage.upload(dir.resolve("missing"), "result") }
    val cancellation = CancellationException("cancelled")
    val actual = assertThrows<CancellationException> {
      storage.write("result", object : InputStream() { override fun read(): Int = throw cancellation })
    }
    assertEquals(cancellation.message, actual.message)
  }

  @Test
  fun `checksum mismatch is permanent and has no exhaustion marker`() = runTest {
    val count = AtomicInteger()
    server.createContext("/bad-checksum") { exchange ->
      count.incrementAndGet()
      exchange.sendResponseHeaders(200, 4)
      exchange.responseBody.use { it.write("data".toByteArray()) }
    }
    val storage = org.jetbrains.ifed.artifactStorage.factory.createArtifactStorage(
      ArtifactStorageSpec.Http("http://localhost:$serverPort"))
    val target = dir.resolve("bad-checksum")
    assertThrows<org.jetbrains.ifed.artifactStorage.factory.ChecksumMismatchException> {
      storage.download(ArtifactReference("bad-checksum", "0".repeat(64)), target)
    }
    assertEquals(1, count.get())
    assertEquals(false, Files.exists(target))
  }

  @BeforeEach
  fun setup() {
    storedContent.clear()
    server = HttpServer.create(InetSocketAddress(0), 0)
    serverPort = server.address.port

    server.createContext("/") { exchange ->
      val path = exchange.requestURI.path
      when (exchange.requestMethod) {
        "GET" -> {
          val content = storedContent[path]
          if (content != null) {
            exchange.sendResponseHeaders(200, content.size.toLong())
            exchange.responseBody.use { it.write(content) }
          } else {
            exchange.sendResponseHeaders(404, 0)
            exchange.responseBody.close()
          }
        }

        "PUT" -> {
          val content = exchange.requestBody.readBytes()
          storedContent[path] = content
          exchange.sendResponseHeaders(200, 0)
          exchange.responseBody.close()
        }

        else -> {
          exchange.sendResponseHeaders(405, 0)
          exchange.responseBody.close()
        }
      }
    }
    server.start()
  }

  @AfterEach
  fun teardown() {
    server.stop(0)
  }

  @Test
  fun testRead() = runTest {
    val storage = HttpStorage(ArtifactStorageSpec.Http("http://localhost:$serverPort"))
    storedContent["/test.txt"] = "file content".toByteArray()

    val content = storage.read(ArtifactReference("/test.txt", "")).use { it.readBytes().decodeToString() }
    assertEquals("file content", content)
  }

  @Test
  fun testWrite() = runTest {
    val storage = HttpStorage(ArtifactStorageSpec.Http("http://localhost:$serverPort"))
    val ref = storage.write("/test.txt", "file content".toByteArray().inputStream())

    assertEquals("/test.txt", ref.path)
    assertEquals("file content", String(storedContent["/test.txt"]!!))
  }

  // Persistent 500 exhausts all retries and preserves the final HTTP status in its exhaustion marker.
  @Test
  fun testWriteFailure() = runTest {
    val storage = HttpStorage(ArtifactStorageSpec.Http("http://localhost:$serverPort"))
    val requestCount = AtomicInteger(0)

    server.createContext("/error") { exchange ->
      requestCount.incrementAndGet()
      exchange.sendResponseHeaders(500, 0)
      exchange.responseBody.close()
    }

    val ex = assertThrows<StorageRetriesExhaustedException> {
      storage.write("/error", "content".toByteArray().inputStream())
    }
    assertEquals(500, (ex.cause as HttpStorageException).statusCode)
  }

  // Transient write succeeds: 500 on first attempt then 200 — only 2 requests issued.
  @Test
  fun testWriteSucceedsAfterTransientFailure() = runTest {
    val storage = HttpStorage(ArtifactStorageSpec.Http("http://localhost:$serverPort"))
    val requestCount = AtomicInteger(0)
    val receivedBodies = mutableListOf<ByteArray>()

    server.createContext("/retry-write") { exchange ->
      val attempt = requestCount.incrementAndGet()
      val body = exchange.requestBody.readBytes()
      if (attempt == 1) {
        exchange.sendResponseHeaders(500, 0)
        exchange.responseBody.close()
      } else {
        receivedBodies.add(body)
        storedContent[exchange.requestURI.path] = body
        exchange.sendResponseHeaders(200, 0)
        exchange.responseBody.close()
      }
    }

    val ref = storage.write("/retry-write", "payload".toByteArray().inputStream())
    assertEquals("/retry-write", ref.path)
    assertEquals(2, requestCount.get())
  }

  // Transient read succeeds: 500 on first attempt then 200 — only 2 requests issued.
  @Test
  fun testReadSucceedsAfterTransientFailure() = runTest {
    val storage = HttpStorage(ArtifactStorageSpec.Http("http://localhost:$serverPort"))
    val requestCount = AtomicInteger(0)
    val fileBytes = "hello".toByteArray()

    server.createContext("/retry-read") { exchange ->
      val attempt = requestCount.incrementAndGet()
      if (attempt == 1) {
        exchange.sendResponseHeaders(500, 0)
        exchange.responseBody.close()
      } else {
        exchange.sendResponseHeaders(200, fileBytes.size.toLong())
        exchange.responseBody.use { it.write(fileBytes) }
      }
    }

    val content = storage.read(ArtifactReference("/retry-read", "")).use { it.readBytes() }
    assertEquals("hello", content.decodeToString())
    assertEquals(2, requestCount.get())
  }

  // 404 is not retriable — server receives exactly 1 request and HttpStorageException carries statusCode 404.
  @Test
  fun testWriteNonRetriableStatusFastFails() = runTest {
    val storage = HttpStorage(ArtifactStorageSpec.Http("http://localhost:$serverPort"))
    val requestCount = AtomicInteger(0)

    server.createContext("/not-found-write") { exchange ->
      requestCount.incrementAndGet()
      exchange.sendResponseHeaders(404, 0)
      exchange.responseBody.close()
    }

    val ex = assertThrows<HttpStorageException> {
      storage.write("/not-found-write", "data".toByteArray().inputStream())
    }
    assertEquals(404, ex.statusCode)
    assertEquals(1, requestCount.get())
  }

  // 404 on read is not retriable — server receives exactly 1 request.
  @Test
  fun testReadNonRetriableStatusFastFails() = runTest {
    val storage = HttpStorage(ArtifactStorageSpec.Http("http://localhost:$serverPort"))
    val requestCount = AtomicInteger(0)

    server.createContext("/not-found-read") { exchange ->
      requestCount.incrementAndGet()
      exchange.sendResponseHeaders(404, 0)
      exchange.responseBody.close()
    }

    val ex = assertThrows<HttpStorageException> {
      storage.read(ArtifactReference("/not-found-read", ""))
    }
    assertEquals(404, ex.statusCode)
    assertEquals(1, requestCount.get())
  }

  // Persistent 503 exhausts all 5 attempts and preserves statusCode 503.
  @Test
  fun testWriteExhaustsAllRetriesOnPersistentTransient() = runTest {
    val storage = HttpStorage(ArtifactStorageSpec.Http("http://localhost:$serverPort"))
    val requestCount = AtomicInteger(0)

    server.createContext("/always-503-write") { exchange ->
      requestCount.incrementAndGet()
      exchange.sendResponseHeaders(503, 0)
      exchange.responseBody.close()
    }

    val ex = assertThrows<StorageRetriesExhaustedException> {
      storage.write("/always-503-write", "body".toByteArray().inputStream())
    }
    assertEquals(503, (ex.cause as HttpStorageException).statusCode)
    assertEquals(5, requestCount.get())
  }

  // Persistent 503 on read exhausts all 5 attempts.
  @Test
  fun testReadExhaustsAllRetriesOnPersistentTransient() = runTest {
    val storage = HttpStorage(ArtifactStorageSpec.Http("http://localhost:$serverPort"))
    val requestCount = AtomicInteger(0)

    server.createContext("/always-503-read") { exchange ->
      requestCount.incrementAndGet()
      exchange.sendResponseHeaders(503, 0)
      exchange.responseBody.close()
    }

    val ex = assertThrows<StorageRetriesExhaustedException> {
      storage.read(ArtifactReference("/always-503-read", ""))
    }
    assertEquals(503, (ex.cause as HttpStorageException).statusCode)
    assertEquals(5, requestCount.get())
  }

  // Buffered body replays correctly: bytes received on the successful retry equal the input bytes.
  @Test
  fun testWriteBodyReplaysCorrectlyOnRetry() = runTest {
    val storage = HttpStorage(ArtifactStorageSpec.Http("http://localhost:$serverPort"))
    val requestCount = AtomicInteger(0)
    var capturedBody: ByteArray? = null
    val inputBytes = "replay-check-content".toByteArray()

    server.createContext("/body-replay") { exchange ->
      val attempt = requestCount.incrementAndGet()
      val body = exchange.requestBody.readBytes()
      if (attempt == 1) {
        exchange.sendResponseHeaders(500, 0)
        exchange.responseBody.close()
      } else {
        capturedBody = body
        exchange.sendResponseHeaders(200, 0)
        exchange.responseBody.close()
      }
    }

    storage.write("/body-replay", inputBytes.inputStream())
    assertEquals(2, requestCount.get())
    assertEquals(inputBytes.toList(), capturedBody!!.toList())
  }

  // HttpStorageException is an IOException — contracts depending on IOException still hold.
  @Test
  fun testHttpStorageExceptionIsIoException() = runTest {
    val storage = HttpStorage(ArtifactStorageSpec.Http("http://localhost:$serverPort"))

    server.createContext("/io-ex-check") { exchange ->
      exchange.sendResponseHeaders(503, 0)
      exchange.responseBody.close()
    }

    assertThrows<IOException> {
      storage.write("/io-ex-check", "x".toByteArray().inputStream())
    }
  }

  @Test
  fun testWriteAccess() = runTest {
    val storage = HttpStorage(ArtifactStorageSpec.Http("http://localhost:$serverPort"))
    val accessUrl = storage.writeAccess("/test.txt", java.time.Duration.ofMinutes(5))
    assertEquals("/test.txt", accessUrl)
  }

  @Test
  fun testPathTraversalBlocked() = runTest {
    val storage = HttpStorage(ArtifactStorageSpec.Http("http://localhost:$serverPort"))
    assertThrows<IllegalArgumentException> {
      storage.read(ArtifactReference("../etc/passwd", ""))
    }
    assertThrows<IllegalArgumentException> {
      storage.read(ArtifactReference("/path/../secret", ""))
    }
    assertThrows<IllegalArgumentException> {
      storage.write("../etc/passwd", "content".toByteArray().inputStream())
    }
  }

  @Test
  fun testProtocolRelativeUrlBlocked() = runTest {
    val storage = HttpStorage(ArtifactStorageSpec.Http("http://localhost:$serverPort"))
    assertThrows<IllegalArgumentException> {
      storage.read(ArtifactReference("//evil.com/path", ""))
    }
    assertThrows<IllegalArgumentException> {
      storage.write("//evil.com/path", "content".toByteArray().inputStream())
    }
  }

  @Test
  fun testSchemeInjectionBlocked() = runTest {
    val storage = HttpStorage(ArtifactStorageSpec.Http("http://localhost:$serverPort"))
    assertThrows<IllegalArgumentException> {
      storage.read(ArtifactReference("http://evil.com/path", ""))
    }
    assertThrows<IllegalArgumentException> {
      storage.write("https://evil.com/path", "content".toByteArray().inputStream())
    }
  }

  @Test
  fun testUserinfoInjectionBlocked() = runTest {
    val storage = HttpStorage(ArtifactStorageSpec.Http("http://localhost:$serverPort"))
    assertThrows<IllegalArgumentException> {
      storage.read(ArtifactReference("user@evil.com/path", ""))
    }
    assertThrows<IllegalArgumentException> {
      storage.write("@evil.com/path", "content".toByteArray().inputStream())
    }
  }

  @Test
  fun testFragmentInjectionBlocked() = runTest {
    val storage = HttpStorage(ArtifactStorageSpec.Http("http://localhost:$serverPort"))
    assertThrows<IllegalArgumentException> {
      storage.read(ArtifactReference("/path#fragment", ""))
    }
    assertThrows<IllegalArgumentException> {
      storage.write("/path#fragment", "content".toByteArray().inputStream())
    }
  }

  @Test
  fun testValidNestedPathsAllowed() = runTest {
    val storage = HttpStorage(ArtifactStorageSpec.Http("http://localhost:$serverPort"))
    storedContent["/artifacts/task-123/state.bin"] = "data".toByteArray()

    val content = storage.read(ArtifactReference("/artifacts/task-123/state.bin", "")).use { it.readBytes().decodeToString() }
    assertEquals("data", content)

    storage.write("/artifacts/task-456/output.bin", "output".toByteArray().inputStream())
    assertEquals("output", String(storedContent["/artifacts/task-456/output.bin"]!!))
  }

  // The matrix itself is pinned in StorageStatusTest; this only proves the delegation.
  @ParameterizedTest(name = "status={0} -> transient={1}")
  @CsvSource("404, false", "503, true")
  fun `HttpStorageException transient follows the retriable status matrix`(status: Int, expected: Boolean) {
    assertEquals(expected, HttpStorageException(status, "x").transient)
  }

  @Test
  fun `HttpStorageException with a null status code is transient`() {
    assertEquals(true, HttpStorageException(null, "x").transient)
  }
}
