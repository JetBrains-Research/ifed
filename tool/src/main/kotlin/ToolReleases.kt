package org.jetbrains.ifed.tool

import com.fasterxml.jackson.databind.ObjectMapper
import java.io.File
import java.security.MessageDigest

object ToolReleases {
  const val DEFAULT_CHANNEL = "stable"
  private const val DEFAULT_REPOSITORY = "JetBrains-Research/ifed"
  private val versionPattern = Regex("""\d{6}\.[0-9a-f]{8}""")
  private val checksumPattern = Regex("""([0-9a-f]{64})  (ifed-\d{6}\.[0-9a-f]{8}\.tar\.gz)\n?""")
  private val mapper = ObjectMapper()

  val repository: String
    get() = System.getenv("IFED_RELEASE_REPOSITORY") ?: DEFAULT_REPOSITORY

  fun apiUrl(page: Int): String {
    val base = System.getenv("IFED_RELEASES_API_URL") ?: "https://api.github.com/repos/$repository/releases?per_page=100"
    return "$base${if ('?' in base) '&' else '?'}page=$page"
  }

  fun releaseApiUrl(version: String): String {
    val base = System.getenv("IFED_RELEASES_API_URL")?.substringBefore('?')
      ?: "https://api.github.com/repos/$repository/releases"
    return "${base.trimEnd('/')}/tags/tool-v${requireVersion(version)}"
  }

  val downloadBase: String
    get() = (System.getenv("IFED_RELEASE_DOWNLOAD_BASE") ?: "https://github.com/$repository/releases/download").trimEnd('/')

  fun requireChannel(channel: String): String {
    require(channel == "stable" || channel == "stgn") { "Unsupported CLI channel: $channel (expected stable or stgn)" }
    return channel
  }

  fun latestVersion(json: String, channel: String): String? {
    requireChannel(channel)
    val releases = mapper.readTree(json)
    require(releases.isArray) { "GitHub Releases response must be an array" }
    for (release in releases) {
      if (release.path("draft").asBoolean(false)) continue
      if (channel == "stable" && release.path("prerelease").asBoolean(false)) continue
      val tag = release.path("tag_name").asText()
      val candidate = tag.removePrefix("tool-v")
      if (tag.startsWith("tool-v") && versionPattern.matches(candidate)) return candidate
    }
    return null
  }

  fun hasReleases(json: String): Boolean {
    val releases = mapper.readTree(json)
    require(releases.isArray) { "GitHub Releases response must be an array" }
    return releases.size() > 0
  }

  fun requirePublishedVersion(json: String, version: String, channel: String): String {
    requireChannel(channel)
    val release = mapper.readTree(json)
    require(release.isObject && release.path("tag_name").asText() == "tool-v${requireVersion(version)}") {
      "No tool-v$version release found"
    }
    require(!release.path("draft").asBoolean(false)) { "tool-v$version is still a draft" }
    require(channel == "stgn" || !release.path("prerelease").asBoolean(false)) {
      "tool-v$version has not been promoted to stable"
    }
    return version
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
