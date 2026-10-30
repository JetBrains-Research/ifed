package org.jetbrains.ifed.tool

import org.jetbrains.ifed.common.std.deleteRecursivelyNoFollow
import io.ktor.client.*
import io.ktor.client.engine.cio.*
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.plugins.ClientRequestException
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.HttpStatusCode
import io.ktor.utils.io.jvm.javaio.toInputStream
import kotlinx.cli.ArgType
import kotlinx.cli.ExperimentalCli
import kotlinx.cli.Subcommand
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.io.File
import java.net.SocketTimeoutException
import java.nio.file.Files
import kotlin.system.exitProcess

@OptIn(ExperimentalCli::class)
class UpgradeCmd : Subcommand("upgrade", "Download and install a specific or latest version of ifed") {
  private val force by option(
    ArgType.Boolean,
    fullName = "force",
    shortName = "f",
    description = "Force upgrade even if already on the target version"
  )

  private val channel by option(
    ArgType.String,
    fullName = "channel",
    shortName = "c",
    description = "Release channel: stable or stgn (default: saved channel or stable)"
  )

  private val version by option(
    ArgType.String,
    fullName = "version",
    shortName = "V",
    description = "Version to install (omit for latest)"
  )

  private val httpClient by lazy {
    HttpClient(CIO) {
      expectSuccess = true
      engine {
        // Per-attempt budget; downloadToFile retries transient failures up to MAX_DOWNLOAD_ATTEMPTS.
        requestTimeout = 300_000  // 5 minutes
      }
    }
  }

  // Streams the response straight to disk (the archive is large; never buffer it in memory) and
  // retries transient failures — not just timeouts — up to MAX_DOWNLOAD_ATTEMPTS.
  private suspend fun downloadToFile(url: String, dest: File) {
    var attempt = 0
    while (true) {
      try {
        httpClient.prepareGet(url).execute { response ->
          withContext(Dispatchers.IO) {
            response.bodyAsChannel().toInputStream().use { input ->
              dest.outputStream().use { out -> input.copyTo(out) }
            }
          }
        }
        return
      } catch (e: Exception) {
        attempt++
        if (!isTransient(e) || attempt >= MAX_DOWNLOAD_ATTEMPTS) throw e
        println()
        println("Warning: download failed (attempt $attempt/$MAX_DOWNLOAD_ATTEMPTS): ${e.message ?: e::class.simpleName}. Retrying in ${RETRY_DELAY_MS / 1000}s...")
        delay(RETRY_DELAY_MS)
        print("Downloading new version...")
      }
    }
  }

  private suspend fun downloadReleaseAsset(version: String, assetName: String, destination: File) {
    val url = "${ToolReleases.downloadBase}/tool-v$version/$assetName"
    try {
      downloadToFile(url, destination)
    } catch (error: ClientRequestException) {
      if (error.response.status !in setOf(HttpStatusCode.NotFound, HttpStatusCode.Forbidden)) throw error
      withContext(Dispatchers.IO) { GitHubReleaseAccess.downloadAsset(version, assetName, destination.toPath()) }
    }
  }

  // Worth retrying: timeouts and network IO errors (reset/refused/EOF). Not permanent failures.
  private fun isTransient(e: Throwable): Boolean {
    var cur: Throwable? = e
    while (cur != null) {
      if (cur is HttpRequestTimeoutException || cur is SocketTimeoutException || cur is java.io.IOException) return true
      val msg = cur.message?.lowercase() ?: ""
      if ("timeout" in msg || "reset" in msg || "refused" in msg || "closed" in msg) return true
      cur = cur.cause
    }
    return false
  }

  companion object {
    private const val RETRY_DELAY_MS = 3_000L
    private const val MAX_DOWNLOAD_ATTEMPTS = 5
  }

  override fun execute() = runBlocking {
    val savedChannel = VersionChecker.getChannel()
    val effectiveChannel = try {
      ToolReleases.requireChannel(channel ?: savedChannel)
    } catch (error: IllegalArgumentException) {
      println("Error: ${error.message}")
      exitProcess(1)
    }
    val targetVersion: String
    val pinned: Boolean

    val requestedVersion = version
    if (requestedVersion != null) {
      targetVersion = try {
        GitHubReleaseAccess.requireVersion(httpClient, requestedVersion, effectiveChannel)
      } catch (e: Exception) {
        println("Error: ${e.message}")
        exitProcess(1)
      }
      pinned = true
      println("Installing version: $targetVersion (channel: $effectiveChannel)")
    } else {
      print("Checking GitHub Releases for '$effectiveChannel' updates...")
      targetVersion = try {
        GitHubReleaseAccess.latestVersion(httpClient, effectiveChannel)
      } catch (e: Exception) {
        println(" failed!")
        println("Error: Unable to check for updates: $e")
        exitProcess(1)
      }
      pinned = false
      println(" done!")
    }

    val currentVersion = VersionChecker.getCurrentVersion()
    if (currentVersion == targetVersion && force != true) {
      if (channel != null && channel != savedChannel) {
        VersionChecker.setChannel(effectiveChannel)
        println("Switched channel: $savedChannel → $effectiveChannel")
      }
      println("You are already on version: $targetVersion")
      return@runBlocking
    }

    if (force == true && currentVersion == targetVersion) {
      println("Forcing reinstall of version: $targetVersion")
    } else if (!pinned) {
      println("New version available: $targetVersion")
    }

    val installDir = File(System.getProperty("user.home"), ".local/ifed")
    if (!installDir.exists()) {
      println("Error: ifed installation directory not found at: $installDir")
      println("Please run the installation script first")
      exitProcess(1)
    }

    val archiveName = ToolReleases.archiveName(targetVersion)
    val tempFile = withContext(Dispatchers.IO) {
      Files.createTempFile("ifed-upgrade-", ".tar.gz").toFile()
    }

    try {
      print("Downloading new version...")
      downloadReleaseAsset(targetVersion, archiveName, tempFile)
      println(" done! (${tempFile.length() / 1024} KB)")
      print("Verifying SHA-256...")
      val checksumFile = withContext(Dispatchers.IO) {
        Files.createTempFile("ifed-upgrade-checksum-", ".sha256").toFile()
      }
      val checksum = try {
        downloadReleaseAsset(targetVersion, "$archiveName.sha256", checksumFile)
        checksumFile.readText()
      } finally {
        checksumFile.delete()
      }
      withContext(Dispatchers.IO) { ToolReleases.verifyArchive(tempFile, checksum, targetVersion) }
      println(" done!")
      val tempDir = withContext(Dispatchers.IO) {
        Files.createTempDirectory("ifed-upgrade-").toFile()
      }

      print("Extracting...")
      val extractProcess = ProcessBuilder("tar", "-xzf", tempFile.absolutePath, "-C", tempDir.absolutePath).start()
      val exitCode = extractProcess.waitFor()
      if (exitCode != 0) {
        throw RuntimeException("Failed to extract archive (exit code: $exitCode)")
      }

      println(" done!")
      val backupDir = File(installDir.parentFile, "ifed-backup-${System.currentTimeMillis()}")
      print("Creating backup...")
      installDir.copyRecursively(backupDir)
      println(" done!")

      try {
        print("Installing new version...")
        deleteRecursivelyNoFollow(installDir.toPath())
        installDir.mkdirs()
        val extractedDir = File(tempDir, "ifed")
        if (!extractedDir.exists()) {
          throw RuntimeException("Extracted directory not found")
        }

        extractedDir.copyRecursively(installDir)
        File(installDir, "ifed").setExecutable(true)
        File(installDir, "version.txt").writeText(targetVersion)
        println(" done!")

        deleteRecursivelyNoFollow(backupDir.toPath())
        try {
          // Read the completion file from the newly-installed JAR, NOT the
          // running JVM's classpath (which still has the old JAR loaded).
          val newJar = File(installDir, "ifed.jar")
          val result = ShellCompletions().install(sourceJar = newJar)
          println("Shell completions: $result")
        } catch (e: Exception) {
          println("Shell completions: skipped (${e.message})")
        }

        if (pinned) {
          VersionChecker.disableUpdateCheck()
        } else {
          VersionChecker.enableUpdateCheck()
        }

        VersionChecker.setChannel(effectiveChannel)
        if (channel != null && channel != savedChannel) {
          println("Switched channel: $savedChannel → $effectiveChannel")
        }

        VersionChecker.appendVersionHistory(targetVersion)

        println("Upgrade successful!")
        println("New version: $targetVersion")
        println("Version history: ${VersionChecker.versionHistoryFile.absolutePath}")
      } catch (e: Throwable) {
        println(" failed!")
        print("Restoring from backup...")
        deleteRecursivelyNoFollow(installDir.toPath())
        backupDir.copyRecursively(installDir)
        println(" done!")
        throw e
      } finally {
        deleteRecursivelyNoFollow(tempDir.toPath())
      }
    } catch (e: Throwable) {
      // Print the exception itself (class + message + stack), never a bare null message.
      println("\nError during upgrade: $e")
      e.printStackTrace()
      exitProcess(1)
    } finally {
      tempFile.delete()
      httpClient.close()
    }
  }
}
