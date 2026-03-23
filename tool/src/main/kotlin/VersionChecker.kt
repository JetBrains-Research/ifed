package org.jetbrains.ifed.tool

import io.ktor.client.*
import io.ktor.client.engine.cio.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import kotlinx.coroutines.runBlocking
import java.io.File
import java.time.Instant
import java.time.temporal.ChronoUnit

object VersionChecker {
  private const val UPDATE_CHECK_INTERVAL_HOURS = 1L
  private const val REPO_URL = "https://packages.jetbrains.team/files/p/fed/fedor/ifed/tool"
  const val DEFAULT_CHANNEL = "stable"

  fun channelUrl(channel: String = DEFAULT_CHANNEL): String = "$REPO_URL/$channel"
  fun latestUrl(channel: String = DEFAULT_CHANNEL): String = "${channelUrl(channel)}/latest.txt"

  private val ifedDir = File(System.getProperty("user.home"), ".ifed")
  private val updateCheckFile = File(ifedDir, "update-check")
  private val updateCheckDisabledFile = File(ifedDir, "update-check-disabled")
  private val channelFile = File(ifedDir, "channel")
  val versionHistoryFile = File(ifedDir, "version_history")
  private val httpClient by lazy {
    HttpClient(CIO) {
      engine {
        requestTimeout = 5000 // 5-second timeout
      }
    }
  }

  fun getCurrentVersion(): String {

    val installDir = File(System.getProperty("user.home"), ".local/ifed")
    val versionFile = File(installDir, "version.txt")

    if (versionFile.exists()) {
      return try {
        versionFile.readText().trim()
      } catch (_: Exception) {
        "unknown"
      }
    }

    return "dev"
  }

  fun getChannel(): String = try {
    if (channelFile.exists()) channelFile.readText().trim() else DEFAULT_CHANNEL
  } catch (_: Exception) {
    DEFAULT_CHANNEL
  }

  fun setChannel(channel: String) {
    ifedDir.mkdirs()
    if (channel == DEFAULT_CHANNEL) channelFile.delete()
    else channelFile.writeText(channel)
  }

  fun disableUpdateCheck() {
    ifedDir.mkdirs()
    updateCheckDisabledFile.writeText("disabled")
  }

  fun enableUpdateCheck() {
    updateCheckDisabledFile.delete()
  }

  fun isUpdateCheckDisabled(): Boolean = updateCheckDisabledFile.exists()

  fun appendVersionHistory(version: String) {
    ifedDir.mkdirs()
    val timestamp = java.time.LocalDateTime.now().format(java.time.format.DateTimeFormatter.ISO_LOCAL_DATE_TIME)
    versionHistoryFile.appendText("$timestamp $version\n")
  }

  fun shouldCheckForUpdate(): Boolean {
    if (isUpdateCheckDisabled()) {
      return false
    }
    if (!updateCheckFile.exists()) {
      return true
    }

    val lastCheck = try {
      Instant.ofEpochMilli(updateCheckFile.readText().toLong())
    } catch (_: Exception) {
      return true
    }

    return ChronoUnit.HOURS.between(lastCheck, Instant.now()) >= UPDATE_CHECK_INTERVAL_HOURS
  }

  fun checkForUpdate(): UpdateStatus = runBlocking {
    try {
      updateCheckFile.parentFile?.mkdirs()
      val latestVersion = httpClient.get(latestUrl(getChannel())).bodyAsText().trim()
      val currentVersion = getCurrentVersion()
      updateCheckFile.writeText(Instant.now().toEpochMilli().toString())
      when {
        currentVersion == "unknown" -> UpdateStatus.Unknown
        latestVersion == currentVersion -> UpdateStatus.UpToDate
        else -> UpdateStatus.UpdateAvailable(latestVersion)
      }
    } catch (_: Exception) {
      UpdateStatus.CheckFailed
    }
  }

  fun checkSilently(): UpdateStatus? {
    if (!shouldCheckForUpdate()) return null
    return checkForUpdate()
  }

  sealed class UpdateStatus {
    object UpToDate : UpdateStatus()
    object Unknown : UpdateStatus()
    object CheckFailed : UpdateStatus()
    data class UpdateAvailable(val newVersion: String) : UpdateStatus()
  }
}
