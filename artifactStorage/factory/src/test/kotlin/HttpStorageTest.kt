import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.test.runTest
import kotlinx.io.bytestring.decodeToString
import kotlinx.io.bytestring.encodeToByteString
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.artifactStorage.factory.HttpStorage
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.net.InetSocketAddress

class HttpStorageTest {
  private lateinit var server: HttpServer
  private var serverPort: Int = 0
  private val storedContent = mutableMapOf<String, ByteArray>()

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

    val content = storage.read(ArtifactReference("/test.txt", ""))
    assertEquals("file content", content.decodeToString())
  }

  @Test
  fun testWrite() = runTest {
    val storage = HttpStorage(ArtifactStorageSpec.Http("http://localhost:$serverPort"))
    val ref = storage.write("/test.txt", "file content".encodeToByteString())

    assertEquals("/test.txt", ref.path)
    assertEquals("file content", String(storedContent["/test.txt"]!!))
  }

  @Test
  fun testWriteFailure() = runTest {
    val storage = HttpStorage(ArtifactStorageSpec.Http("http://localhost:$serverPort"))

    server.createContext("/error") { exchange ->
      exchange.sendResponseHeaders(500, 0)
      exchange.responseBody.close()
    }

    assertThrows<RuntimeException> {
      storage.write("/error", "content".encodeToByteString())
    }
  }

  @Test
  fun testWriteAccess() = runTest {
    val storage = HttpStorage(ArtifactStorageSpec.Http("http://localhost:$serverPort"))
    val accessUrl = storage.writeAccess("/test.txt", java.time.Duration.ofMinutes(5))
    assertEquals("/test.txt", accessUrl)
  }
}
