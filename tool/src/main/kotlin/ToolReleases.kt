package org.jetbrains.ifed.tool

import com.fasterxml.jackson.databind.ObjectMapper
import java.io.File
import java.security.MessageDigest

object ToolReleases {
  private const val REPOSITORY = "JetBrains-Research/ifed"
  private val versionPattern = Regex("""\d{6}\.[0-9a-f]{8}""")
  private val checksumPattern = Regex("""([0-9a-f]{64})  (ifed-\d{6}\.[0-9a-f]{8}\.tar\.gz)\n?""")
  private val mapper = ObjectMapper()

  val apiUrl: String
    get() = System.getenv("IFED_RELEASES_API_URL") ?: "https://api.github.com/repos/$REPOSITORY/releases?per_page=100"

  val downloadBase: String
    get() = (System.getenv("IFED_RELEASE_DOWNLOAD_BASE") ?: "https://github.com/$REPOSITORY/releases/download").trimEnd('/')

  fun latestVersion(json: String): String {
    val releases = mapper.readTree(json)
    require(releases.isArray) { "GitHub Releases response must be an array" }
    for (release in releases) {
      if (release.path("draft").asBoolean(false)) continue
      val tag = release.path("tag_name").asText()
      val candidate = tag.removePrefix("tool-v")
      if (tag.startsWith("tool-v") && versionPattern.matches(candidate)) return candidate
    }
    error("No published tool-v<version> release found in the first 100 GitHub releases")
  }

  fun requireVersion(version: String): String {
    require(versionPattern.matches(version)) { "Invalid tool version: $version" }
    return version
  }

  fun archiveName(version: String): String = "ifed-${requireVersion(version)}.tar.gz"

  fun archiveUrl(version: String): String = "$downloadBase/tool-v${requireVersion(version)}/${archiveName(version)}"

  fun expectedChecksum(checksumFile: String, version: String): String {
    val match = checksumPattern.matchEntire(checksumFile)
    require(match != null && match.groupValues[2] == archiveName(version)) { "Invalid checksum file for ${archiveName(version)}" }
    return match.groupValues[1]
  }

  fun verifyArchive(archive: File, checksumFile: String, version: String) {
    val expected = expectedChecksum(checksumFile, version)
    val digest = MessageDigest.getInstance("SHA-256")
    archive.inputStream().use { input ->
      val buffer = ByteArray(8192)
      while (true) {
        val count = input.read(buffer)
        if (count < 0) break
        digest.update(buffer, 0, count)
      }
    }
    val actual = digest.digest().joinToString("") { "%02x".format(it) }
    require(actual == expected) { "SHA-256 mismatch for ${archiveName(version)}" }
  }
}
