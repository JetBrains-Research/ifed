package org.jetbrains.ifed.artifactStorage.gcp.client

import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Duration

class GcsEmulatorSignerTest {
  @Test
  fun `emulator access URL is signed without a stored key`() = runTest {
    val storage = GcsBucket(
      ArtifactStorageSpec.Gcs(
        bucketName = "test-bucket",
        projectId = "test-project",
        prefix = "",
        endpoint = "http://localhost:15003",
      )
    )

    val url = storage.writeAccess("test/object", Duration.ofMinutes(5))

    assertTrue(url.contains("X-Goog-Signature="))
  }
}
