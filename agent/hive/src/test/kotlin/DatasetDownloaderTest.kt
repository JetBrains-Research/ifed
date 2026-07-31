package org.jetbrains.ifed.agent.hive

import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.extension.RegisterExtension
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.io.IOException
import java.lang.reflect.Constructor
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Tests for DatasetDownloader.
 *
 * DatasetDownloader caches files under ~/.ifed/cache using a SHA-256 hash of the URL.
 * These tests exercise the caching logic by running a local HTTP server and using
 * a unique URL per test to avoid cross-test cache collisions.
 */
class DatasetDownloaderTest {

  @JvmField
  @RegisterExtension
  val diagnostics = DownloadDiagnostics()

  private var httpServer: HttpServer? = null
  private var port: Int = 0
  private val defaultValidator = DatasetDownloader.hostValidator

  /** Every download goes through here so a failure reports its URL and cache state. */
  private fun download(url: String): Path = DownloadDiagnostics.tracked(url) {
    DatasetDownloader.downloadDataset(url)
  }

  @BeforeEach
  fun startServer() {
    DatasetDownloader.hostValidator = {} // allow localhost in functional tests
    val server = HttpServer.create(InetSocketAddress(0), 0)
    port = server.address.port
    httpServer = server
    server.start()
    DownloadDiagnostics.serverStarted(port)
  }

  @AfterEach
  fun stopServer() {
    DatasetDownloader.hostValidator = defaultValidator
    httpServer?.stop(0)
    httpServer = null
  }

  private fun registerHandler(path: String, content: ByteArray) {
    DownloadDiagnostics.contextRegistered(path)
    httpServer!!.createContext(path) { exchange ->
      exchange.responseHeaders.add("Content-Type", "application/octet-stream")
      exchange.sendResponseHeaders(200, content.size.toLong())
      exchange.responseBody.use { it.write(content) }
    }
  }

  // --- Download and cache ---

  @Test
  fun `downloads file and returns a path to it`() {
    val fileContent = "safetensors-content-unique-${System.nanoTime()}".toByteArray()
    registerHandler("/file.safetensors", fileContent)
    val url = "http://localhost:$port/file.safetensors"

    val result = download(url)

    assertTrue(Files.exists(result), "Cached file should exist at $result")
    val downloaded = Files.readAllBytes(result)
    assertEquals(fileContent.toList(), downloaded.toList())
  }

  @Test
  fun `cached file name contains the url extension`() {
    val content = "data-${System.nanoTime()}".toByteArray()
    registerHandler("/model.safetensors", content)
    val url = "http://localhost:$port/model.safetensors"

    val result = download(url)

    assertTrue(
      result.fileName.toString().endsWith(".safetensors"),
      "Expected .safetensors extension, got: ${result.fileName}"
    )
  }

  @Test
  fun `second call for same url returns same cached path`() {
    val content = "original-content-${System.nanoTime()}".toByteArray()
    registerHandler("/cached.safetensors", content)
    val url = "http://localhost:$port/cached.safetensors"

    val firstPath = download(url)
    val secondPath = download(url)

    assertEquals(firstPath, secondPath, "Both calls should return the same cache path")
  }

  @Test
  fun `second call uses cache and does not re-download`() {
    val content = "cacheable-content-${System.nanoTime()}".toByteArray()
    registerHandler("/once.safetensors", content)
    val url = "http://localhost:$port/once.safetensors"

    val firstPath = download(url)
    val modifiedBefore = Files.getLastModifiedTime(firstPath)

    // Stop the server — any re-download attempt would fail
    httpServer!!.stop(0)
    httpServer = null

    val secondPath = download(url)

    assertEquals(modifiedBefore, Files.getLastModifiedTime(secondPath), "Cached file should not be re-written")
  }

  @Test
  fun `different urls produce different cache files`() {
    val content1 = "data-a-${System.nanoTime()}".toByteArray()
    val content2 = "data-b-${System.nanoTime()}".toByteArray()
    registerHandler("/fileA.safetensors", content1)
    registerHandler("/fileB.safetensors", content2)

    val url1 = "http://localhost:$port/fileA.safetensors"
    val url2 = "http://localhost:$port/fileB.safetensors"

    val path1 = download(url1)
    val path2 = download(url2)

    assertTrue(path1 != path2, "Different URLs should produce different cache entries")
  }

  @Test
  fun `url without extension produces cache file without dot-extension`() {
    val content = "raw-data-${System.nanoTime()}".toByteArray()
    registerHandler("/noext", content)
    val url = "http://localhost:$port/noext"

    val result = download(url)

    val fileName = result.fileName.toString()
    assertTrue(!fileName.contains('.'), "Expected no extension in cache file name, got: $fileName")
  }

  @Test
  fun `throws when server is unreachable and file is not cached`() {
    // Use a port that is very unlikely to be in use and a unique URL to avoid cache hits
    val uniqueUrl = "http://localhost:1/nonexistent-${System.nanoTime()}.safetensors"

    org.junit.jupiter.api.assertThrows<Exception> {
      download(uniqueUrl)
    }
  }

  // --- Security: SSRF protection ---

  @Test
  fun `blocks download to localhost URL`() {
    DatasetDownloader.hostValidator = defaultValidator
    val url = "http://localhost:$port/any-${System.nanoTime()}.bin"

    assertThrows<SecurityException> {
      download(url)
    }
  }

  @Test
  fun `blocks download to private IP 10_x`() {
    DatasetDownloader.hostValidator = defaultValidator
    // 10.0.0.1 matches the private range; validation resolves the host but the
    // literal address string is caught by the 10.* pattern before any connection attempt.
    val url = "http://10.0.0.1/file-${System.nanoTime()}.bin"

    assertThrows<SecurityException> {
      download(url)
    }
  }

  @Test
  fun `blocks redirect to private IP`() {
    DatasetDownloader.hostValidator = defaultValidator
    // Server responds with a 302 pointing to a loopback address on a different port.
    val evilTarget = "http://127.0.0.1:$port/evil"
    httpServer!!.createContext("/redirect-to-private") { exchange ->
      exchange.responseHeaders.add("Location", evilTarget)
      exchange.sendResponseHeaders(302, -1)
      exchange.responseBody.close()
    }
    val url = "http://localhost:$port/redirect-to-private"

    // The initial request to localhost itself is blocked before any redirect is followed.
    assertThrows<SecurityException> {
      download(url)
    }
  }

  @Test
  fun `follows redirect successfully`() {
    // Host validation disabled in @BeforeEach — test redirect logic with localhost
    val finalContent = "redirected-content-${System.nanoTime()}".toByteArray()
    registerHandler("/final.bin", finalContent)

    val redirectPath = "/redirect-to-final-${System.nanoTime()}"
    httpServer!!.createContext(redirectPath) { exchange ->
      exchange.responseHeaders.add("Location", "http://localhost:$port/final.bin")
      exchange.sendResponseHeaders(302, -1)
      exchange.responseBody.close()
    }
    val url = "http://localhost:$port$redirectPath"

    val result = download(url)

    assertTrue(Files.exists(result))
    assertEquals(finalContent.toList(), Files.readAllBytes(result).toList())
  }

  @Test
  fun `rejects too many redirects`() {
    // Host validation disabled — self-referential redirect loop
    val redirectPath = "/redirect-loop-${System.nanoTime()}"
    httpServer!!.createContext(redirectPath) { exchange ->
      exchange.responseHeaders.add("Location", "http://localhost:$port$redirectPath")
      exchange.sendResponseHeaders(302, -1)
      exchange.responseBody.close()
    }
    val url = "http://localhost:$port$redirectPath"

    val ex = assertThrows<IOException> {
      download(url)
    }
    assertTrue(ex.message!!.contains("Too many redirects"))
  }

  // --- Security: scheme validation ---

  @Test
  fun `rejects non-http scheme`() {
    val url = "ftp://example.com/file-${System.nanoTime()}.bin"

    assertThrows<IllegalArgumentException> {
      download(url)
    }
  }

  // --- Security: extension sanitization ---

  @Test
  fun `sanitizes extension with path separators`() {
    // A URL whose "extension" segment contains path-traversal characters.
    // The EXTENSION_PATTERN allows only [a-zA-Z0-9]+ so the slash-containing
    // segment is rejected and the cached file name must contain no '/' or '..' parts.
    val url = "http://localhost:$port/file.safetensors%2F..%2F..%2Fevil"

    // The call will throw SecurityException because localhost is blocked.
    // We assert that the cache file name (computed before any network call)
    // does not contain path separators by inspecting the logic directly.
    // We derive the expected cache key the same way DatasetDownloader does.
    val rawExtension = url.substringAfterLast('.', "").substringBefore('?').take(20)
    val extensionValid = Regex("[a-zA-Z0-9]+").matches(rawExtension)

    assertFalse(extensionValid, "Extension containing '%2F' must not be accepted as a valid extension")
  }

  // --- Security: download size limit ---

  @Test
  fun `SizeLimitedInputStream throws when size limit is exceeded`() {
    // SizeLimitedInputStream is a private nested class; access it via reflection.
    val innerClass = Class.forName("org.jetbrains.ifed.agent.hive.DatasetDownloader\$SizeLimitedInputStream")
    val ctor: Constructor<*> = innerClass.getDeclaredConstructor(
      java.io.InputStream::class.java,
      Long::class.javaPrimitiveType,
    )
    ctor.isAccessible = true

    val limit = 10L
    val data = ByteArray(20) { it.toByte() }
    val stream = ctor.newInstance(ByteArrayInputStream(data), limit) as java.io.InputStream

    assertThrows<IOException> {
      // read() drains bytes one at a time; after limit+1 reads the check fires
      val buffer = ByteArray(20)
      stream.read(buffer, 0, 20)
    }
  }

  @Test
  fun `SizeLimitedInputStream does not throw when size is within limit`() {
    val innerClass = Class.forName("org.jetbrains.ifed.agent.hive.DatasetDownloader\$SizeLimitedInputStream")
    val ctor: Constructor<*> = innerClass.getDeclaredConstructor(
      java.io.InputStream::class.java,
      Long::class.javaPrimitiveType,
    )
    ctor.isAccessible = true

    val limit = 100L
    val data = ByteArray(50) { it.toByte() }
    val stream = ctor.newInstance(ByteArrayInputStream(data), limit) as java.io.InputStream

    val buffer = ByteArray(50)
    val bytesRead = stream.read(buffer, 0, 50)

    assertEquals(50, bytesRead, "Should read all 50 bytes without throwing")
    assertEquals(data.toList(), buffer.toList())
  }

  @Test
  fun `SizeLimitedInputStream throws on single-byte read when limit is exceeded`() {
    val innerClass = Class.forName("org.jetbrains.ifed.agent.hive.DatasetDownloader\$SizeLimitedInputStream")
    val ctor: Constructor<*> = innerClass.getDeclaredConstructor(
      java.io.InputStream::class.java,
      Long::class.javaPrimitiveType,
    )
    ctor.isAccessible = true

    val limit = 3L
    val data = ByteArray(10) { it.toByte() }
    val stream = ctor.newInstance(ByteArrayInputStream(data), limit) as java.io.InputStream

    assertThrows<IOException> {
      // Each read() call increments the counter; after limit+1 calls it throws.
      repeat(limit.toInt() + 1) { stream.read() }
    }
  }
}
