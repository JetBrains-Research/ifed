package org.jetbrains.ifed.artifactStorage.gcp.client

import org.junit.jupiter.api.Assertions.assertEquals
import com.google.cloud.storage.StorageException
import java.io.InputStream
import java.io.IOException
import org.jetbrains.ifed.artifactStorage.api.RemoteStorageFailure
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

class GcsStorageExceptionTest {

  // The matrix itself is pinned in StorageStatusTest; this only proves the delegation.
  @ParameterizedTest(name = "status={0} -> transient={1}")
  @CsvSource("404, false", "503, true")
  fun `transient follows the retriable status matrix`(status: Int, expected: Boolean) {
    assertEquals(expected, GcsStorageException(status, "x", null).transient)
  }

  @Test
  fun `stream failures preserve provider status and remote origin`() {
    val denied = GcsArtifactInputStream(object : InputStream() {
      override fun read(): Int = throw StorageException(403, "private")
    })
    val failure = assertThrows<GcsStorageException> { denied.read() }
    assertEquals(403, (failure as RemoteStorageFailure).statusCode)
    val disconnected = GcsArtifactInputStream(object : InputStream() {
      override fun read(): Int = throw IOException("private")
    })
    assertEquals(null, assertThrows<GcsStorageException> { disconnected.read(ByteArray(2)) }.statusCode)
  }

  @Test
  fun `null status code is transient`() {
    assertEquals(true, GcsStorageException(null, "x", null).transient)
  }
}
