package org.jetbrains.ifed.artifactStorage.gcp.client

import kotlinx.coroutines.test.runTest
import kotlinx.io.bytestring.decodeToString
import kotlinx.io.bytestring.encodeToByteString
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.artifactStorage.gcp.server.StorageEmulator
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import java.nio.file.Path

@Testcontainers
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
    val ref = store.write("some-path/test.txt", "file content".encodeToByteString())
    assertEquals(ref.path, "some-path/test.txt")

    val content = store.read(ref)
    assertEquals("file content", content.decodeToString())
  }
}
