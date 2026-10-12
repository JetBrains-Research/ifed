package org.jetbrains.ifed.artifactStorage.gcp.client

import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.artifactStorage.gcp.server.StorageEmulator
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Path
import java.time.Duration

@Testcontainers
@Tag("docker")
class GcsStorageTest {
  val rootDir: Path = Path.of(requireNotNull(System.getProperty("projectDir")))

  @Container
  val gcs = StorageEmulator("test-project", "test-bucket", rootDir)

  @Test
  fun testReadWrite() = runTest {
    val spec = ArtifactStorageSpec.Gcs(
      projectId = "test-project",
      endpoint = gcs.endpoint,
      bucketName = "test-bucket",
      prefix = "test/prefix",
    )

    val store = GcsBucket(spec)
    val ref = store.write("some-path/test.txt", "file content".byteInputStream())
    assertEquals(ref.path, "some-path/test.txt")

    val content = store.read(ref)
    assertEquals("file content", content.bufferedReader().readText())
  }

  @Test
  fun testSignedWriteWithEphemeralKey() = runTest {
    val store = gcs.storage()
    val accessPath = store.writeAccess("signed.txt", Duration.ofMinutes(5))
    val request = HttpRequest.newBuilder(URI.create("${gcs.endpoint}$accessPath"))
      .PUT(HttpRequest.BodyPublishers.ofString("signed content"))
      .build()

    val response = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString())

    assertTrue(response.statusCode() in 200..299)
    assertEquals("signed content", store.read(ArtifactReference("signed.txt", ""))
      .bufferedReader().readText())
  }
}
