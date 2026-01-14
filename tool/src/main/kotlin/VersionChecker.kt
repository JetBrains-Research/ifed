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
  const val BASE_URL = "https://packages.jetbrains.team/files/p/fed/fedor/ifed"
  const val LATEST_URL = "$BASE_URL/latest.txt"

  private val updateCheckFile = File(System.getProperty("user.home"), ".ifed/update-check")
  private val httpClient = HttpClient(CIO) {
    engine {
      requestTimeout = 5000 // 5-second timeout
    }
  }

  fun getCurrentVersion(): String {
    return try {
      VersionChecker::class.java.getResourceAsStream("/version.txt")?.use {
        it.bufferedReader().readText().trim()
      } ?: "unknown"
    } catch (e: Exception) {
      "unknown"
    }
  }

  fun shouldCheckForUpdate(): Boolean {
    if (!updateCheckFile.exists()) {
      return true
    }

    val lastCheck = try {
      Instant.ofEpochMilli(updateCheckFile.readText().toLong())
    } catch (e: Exception) {
      return true
    }

    return ChronoUnit.HOURS.between(lastCheck, Instant.now()) >= UPDATE_CHECK_INTERVAL_HOURS
  }

  fun checkForUpdate(): UpdateStatus = runBlocking {
    try {
      // Ensure directory exists
      updateCheckFile.parentFile?.mkdirs()

      // Fetch latest version
      val latestVersion = httpClient.get(LATEST_URL).bodyAsText().trim()
      val currentVersion = getCurrentVersion()

      // Update check timestamp
      updateCheckFile.writeText(Instant.now().toEpochMilli().toString())

      when {
        currentVersion == "unknown" -> UpdateStatus.Unknown
        latestVersion == currentVersion -> UpdateStatus.UpToDate
        else -> UpdateStatus.UpdateAvailable(latestVersion)
      }
    } catch (e: Exception) {
      // Silently fail - don't disrupt user workflow
      UpdateStatus.CheckFailed
    }
  }

  fun checkSilently(): UpdateStatus? {
    return if (shouldCheckForUpdate()) {
      try {
        checkForUpdate()
      } catch (e: Exception) {
        null
      }
    } else {
      null
    }
  }

  sealed class UpdateStatus {
    object UpToDate : UpdateStatus()
    object Unknown : UpdateStatus()
    object CheckFailed : UpdateStatus()
    data class UpdateAvailable(val newVersion: String) : UpdateStatus()
  }
}
