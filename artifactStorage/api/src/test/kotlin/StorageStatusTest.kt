package org.jetbrains.ifed.artifactStorage.api

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

class StorageStatusTest {

  // A gone artifact or an expired signature is permanent; the 5xx/408/429 family is not.
  @ParameterizedTest(name = "status={0} -> retriable={1}")
  @CsvSource(
    "404, false",
    "403, false",
    "400, false",
    "503, true",
    "429, true",
    "500, true",
    "502, true",
    "504, true",
    "408, true",
  )
  fun `RETRIABLE holds the transient HTTP status family`(status: Int, expected: Boolean) {
    assertEquals(expected, status in StorageStatus.RETRIABLE)
  }
}
