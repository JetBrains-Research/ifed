package org.jetbrains.ifed.tool

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertNull

class CredentialsTest {
  @TempDir lateinit var directory: Path

  private val credentials = Credentials(
    clientId = "client", clientSecret = "secret", accessToken = "access",
    refreshToken = "refresh", idToken = "id", expiry = Instant.parse("2099-01-01T00:00:00Z"),
  )

  @Test
  fun `saved credentials retain client metadata in the shared SDK format`() {
    val file = directory.resolve("credentials.json").toFile()
    credentials.save(file)
    val json = jacksonObjectMapper().readTree(file)
    assertEquals(setOf("client_id", "client_secret", "access_token", "refresh_token", "id_token", "expiry"),
      json.fieldNames().asSequence().toSet())
    assertEquals("client", json["client_id"].asText())
    assertEquals("secret", json["client_secret"].asText())
    assertEquals(credentials, Credentials.load(file))
  }

  @Test
  fun `old credentials without client metadata require a new login`() {
    val file = directory.resolve("credentials.json").toFile()
    file.writeText("""{"access_token":"access","refresh_token":"refresh","id_token":"id","expiry":"2099-01-01T00:00:00Z"}""")
    assertNull(Credentials.load(file))
  }

  @Test
  fun `blank client metadata cannot be reused`() {
    val file = directory.resolve("credentials.json").toFile()
    for (invalid in listOf(credentials.copy(clientId = ""), credentials.copy(clientSecret = " "))) {
      invalid.save(file)
      assertNull(Credentials.load(file))
    }
  }
}
