package org.jetbrains.ifed.tool

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.security.MessageDigest

class ToolReleasesTest {
  private val version = "261016.a1b2c3d4"

  @Test
  fun `selects newest published tool release and ignores other release families`() {
    val releases = """[
      {"tag_name":"bridge-v99", "draft":false},
      {"tag_name":"tool-v261017.b2c3d4e5", "draft":true},
      {"tag_name":"tool-v$version", "draft":false},
      {"tag_name":"tool-v261015.12345678", "draft":false}
    ]"""
    assertEquals(version, ToolReleases.latestVersion(releases))
    assertThrows(IllegalStateException::class.java) { ToolReleases.latestVersion("""[{"tag_name":"bridge-v1"}]""") }
  }

  @Test
  fun `checks archive digest and exact archive name`() {
    val archive = Files.createTempFile("ifed-test-", ".tar.gz").toFile()
    try {
      archive.writeText("archive")
      val digest = MessageDigest.getInstance("SHA-256").digest(archive.readBytes()).joinToString("") { "%02x".format(it) }
      val checksum = "$digest  ${ToolReleases.archiveName(version)}\n"
      ToolReleases.verifyArchive(archive, checksum, version)
      assertThrows(IllegalArgumentException::class.java) {
        ToolReleases.verifyArchive(archive, "$digest  ifed-other.tar.gz\n", version)
      }
      archive.appendText("tampered")
      assertThrows(IllegalArgumentException::class.java) { ToolReleases.verifyArchive(archive, checksum, version) }
    } finally {
      archive.delete()
    }
  }
}
