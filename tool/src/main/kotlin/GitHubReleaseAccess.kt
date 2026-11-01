package org.jetbrains.ifed.tool

import io.ktor.client.HttpClient
import io.ktor.client.plugins.ClientRequestException
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.deleteIfExists

object GitHubReleaseAccess {
  suspend fun latestVersion(client: HttpClient, channel: String): String {
    ToolReleases.requireChannel(channel)
    for (page in 1..20) {
      val json = readApi(client, ToolReleases.apiUrl(page),
        "repos/${ToolReleases.repository}/releases?per_page=100&page=$page")
      ToolReleases.latestVersion(json, channel)?.let { return it }
      if (!ToolReleases.hasReleases(json)) break
    }
    error("No tool-v<version> release available on channel $channel")
  }

  suspend fun requireVersion(client: HttpClient, version: String, channel: String): String {
    val json = readApi(client, ToolReleases.releaseApiUrl(version),
      "repos/${ToolReleases.repository}/releases/tags/tool-v$version")
    return ToolReleases.requirePublishedVersion(json, version, channel)
  }

  private suspend fun readApi(client: HttpClient, url: String, path: String): String = try {
    client.get(url).bodyAsText()
  } catch (error: ClientRequestException) {
    if (error.response.status !in setOf(HttpStatusCode.NotFound, HttpStatusCode.Forbidden) ||
      !url.startsWith("https://api.github.com/")) throw error
    runGh("api", path, "-H", "Accept: application/vnd.github+json")
  }

  fun downloadAsset(version: String, assetName: String, destination: Path) {
    downloadReleaseAsset("tool-v${ToolReleases.requireVersion(version)}", assetName, destination)
  }

  fun downloadReleaseAsset(tag: String, assetName: String, destination: Path) {
    val directory = Files.createTempDirectory("ifed-release-")
    try {
      runGh("release", "download", tag,
        "--repo", ToolReleases.repository, "--pattern", assetName, "--dir", directory.toString())
      val asset = directory.resolve(assetName)
      require(Files.isRegularFile(asset)) { "GitHub release asset missing: $assetName" }
      Files.move(asset, destination, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
    } finally {
      Files.list(directory).use { entries -> entries.forEach { it.deleteIfExists() } }
      directory.deleteIfExists()
    }
  }

  private fun runGh(vararg arguments: String): String {
    val command = listOf("gh", *arguments)
    val errors = Files.createTempFile("ifed-gh-", ".log")
    try {
      val process = try {
        ProcessBuilder(command).redirectError(errors.toFile()).start()
      } catch (error: java.io.IOException) {
        throw IllegalStateException("This release requires GitHub access. Install gh, run gh auth login, and use an account with access to ${ToolReleases.repository}", error)
      }
      val output = process.inputStream.bufferedReader().use { it.readText() }
      if (process.waitFor() != 0) {
        val detail = Files.readString(errors).ifBlank { output }.take(500)
        throw IllegalStateException("GitHub release access failed. Run gh auth login and ensure your account can read ${ToolReleases.repository}: $detail")
      }
      return output
    } finally {
      errors.deleteIfExists()
    }
  }
}
