package org.jetbrains.ifed.tool

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.security.MessageDigest

class ToolReleasesTest {
  private val version = "261016.a1b2c3d4"

  @Test
  fun `staging selects prereleases while stable selects promoted releases`() {
    val releases = """[
      {"tag_name":"bridge-v99", "draft":false},
      {"tag_name":"tool-v261017.b2c3d4e5", "draft":true},
      {"tag_name":"tool-v261018.c3d4e5f6", "draft":false, "prerelease":true},
      {"tag_name":"tool-v$version", "draft":false, "prerelease":false},
      {"tag_name":"tool-v261015.12345678", "draft":false, "prerelease":false}
    ]"""
    assertEquals("261018.c3d4e5f6", ToolReleases.latestVersion(releases, "stgn"))
    assertEquals(version, ToolReleases.latestVersion(releases, "stable"))
    assertNull(ToolReleases.latestVersion("""[{"tag_name":"bridge-v1"}]""", "stable"))
  }

  @Test
  fun `explicit versions obey promotion status`() {
    val candidate = """{"tag_name":"tool-v$version","draft":false,"prerelease":true}"""
    assertEquals(version, ToolReleases.requirePublishedVersion(candidate, version, "stgn"))
    assertThrows(IllegalArgumentException::class.java) {
      ToolReleases.requirePublishedVersion(candidate, version, "stable")
    }
    val promoted = """{"tag_name":"tool-v$version","draft":false,"prerelease":false}"""
    assertEquals(version, ToolReleases.requirePublishedVersion(promoted, version, "stable"))
    assertThrows(IllegalArgumentException::class.java) { ToolReleases.requireChannel("dev") }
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
