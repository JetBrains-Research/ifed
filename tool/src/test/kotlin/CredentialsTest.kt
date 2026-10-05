package org.jetbrains.ifed.tool

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermissions
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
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

  @Test
  fun `new credentials in a nested directory are owner only`() {
    assumeTrue(Files.getFileAttributeView(directory, PosixFileAttributeView::class.java) != null)
    val target = directory.resolve("nested/credentials.json")
    credentials.save(target.toFile())
    assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(target))
    assertEquals(credentials, Credentials.load(target.toFile()))
  }

  @Test
  fun `replacing readable credentials does not expose new secrets through the old inode`() {
    assumeTrue(Files.getFileAttributeView(directory, PosixFileAttributeView::class.java) != null)
    val target = directory.resolve("credentials.json")
    Files.writeString(target, "old credentials")
    Files.setPosixFilePermissions(target, PosixFilePermissions.fromString("rw-r--r--"))
    val old = Files.createLink(directory.resolve("old.json"), target)
    credentials.save(target.toFile())
    assertEquals("old credentials", Files.readString(old))
    assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(target))
    assertEquals(credentials, Credentials.load(target.toFile()))
    assertEquals(setOf("credentials.json", "old.json"), directoryEntries())
  }

  @Test
  fun `saving replaces a symlink without writing credentials into its target`() {
    assumeTrue(Files.getFileAttributeView(directory, PosixFileAttributeView::class.java) != null)
    val other = Files.writeString(directory.resolve("other.json"), "keep this")
    val target = Files.createSymbolicLink(directory.resolve("credentials.json"), other)
    credentials.save(target.toFile())
    assertFalse(Files.isSymbolicLink(target))
    assertEquals("keep this", Files.readString(other))
    assertEquals(credentials, Credentials.load(target.toFile()))
  }

  @Test
  fun `failed replacement preserves the target and removes temporary credentials`() {
    val target = Files.createDirectory(directory.resolve("credentials.json"))
    Files.writeString(target.resolve("keep"), "keep this")
    assertFailsWith<IOException> { credentials.save(target.toFile()) }
    assertEquals("keep this", Files.readString(target.resolve("keep")))
    assertEquals(setOf("credentials.json"), directoryEntries())
  }

  private fun directoryEntries(): Set<String> = Files.list(directory).use { paths ->
    paths.map { it.fileName.toString() }.toList().toSet()
  }
}
