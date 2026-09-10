package org.jetbrains.ifed.artifactStorage.gcp.client

import org.junit.jupiter.api.Assertions.assertEquals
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
  fun `null status code is transient`() {
    assertEquals(true, GcsStorageException(null, "x", null).transient)
  }
}
