package org.jetbrains.ifed.tool

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Mirrors the Python test_endpoint.py vectors so both normalizers agree. */
class EndpointIdentityTest {
  @Test
  fun `normalization vectors`() {
    val vectors = listOf(
      "http://Example.COM/" to "http://example.com",
      "http://example.com:80/" to "http://example.com",
      "https://example.com:443" to "https://example.com",
      "http://example.com:15004" to "http://example.com:15004",
      "https://example.com:8443/" to "https://example.com:8443",
      "http://example.com/base/" to "http://example.com/base",
      "http://example.com/base/path" to "http://example.com/base/path",
      "HTTP://Host:80/Base/" to "http://host/Base",
      "http://user:pw@example.com:80/" to "http://user:pw@example.com",
      "http://127.0.0.1:55004" to "http://127.0.0.1:55004",
    )
    for ((raw, expected) in vectors) {
      assertEquals(expected, EndpointIdentity.normalize(raw), "normalize($raw)")
    }
  }

  @Test
  fun `localhost and loopback ip are not equated`() {
    assertTrue(EndpointIdentity.conflict("http://localhost:15004", "http://127.0.0.1:15004"))
  }

  @Test
  fun `same target variants do not conflict`() {
    assertFalse(EndpointIdentity.conflict("http://Example.com:80/", "http://example.com"))
    assertFalse(EndpointIdentity.conflict("https://h:443/base/", "https://h/base"))
  }

  @Test
  fun `conflicting ports conflict`() {
    assertTrue(EndpointIdentity.conflict("http://example.com:15004", "http://example.com:55004"))
  }

  @Test
  fun `rejects relative or empty`() {
    assertThrows(IllegalArgumentException::class.java) { EndpointIdentity.normalize("") }
    assertThrows(IllegalArgumentException::class.java) { EndpointIdentity.normalize("example.com/no-scheme") }
  }
}
