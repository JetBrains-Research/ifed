package org.jetbrains.ifed.tool

import io.ktor.client.*
import io.ktor.client.engine.cio.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import kotlinx.cli.ArgType
import kotlinx.cli.ExperimentalCli
import kotlinx.cli.Subcommand
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.io.File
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
    description = "Channel to upgrade from (default: stable)"
  )

  private val version by option(
    ArgType.String,
    fullName = "version",
    shortName = "V",
    description = "Version to install (omit for latest)"
  )

  private val httpClient by lazy {
    HttpClient(CIO) {
      engine {
        requestTimeout = 60000
      }
    }
  }

  override fun execute() = runBlocking {
    val effectiveChannel = channel ?: VersionChecker.DEFAULT_CHANNEL
    val targetVersion: String
    val pinned: Boolean

    val requestedVersion = version
    if (requestedVersion != null) {
      targetVersion = requestedVersion
      pinned = true
      println("Installing version: $targetVersion (channel: $effectiveChannel)")
    } else {
      print("Checking for updates...")
      targetVersion = try {
        httpClient.get(VersionChecker.latestUrl(effectiveChannel)).bodyAsText().trim()
      } catch (e: Exception) {
        println(" failed!")
        println("Error: Unable to check for updates: ${e.message}")
        exitProcess(1)
      }
      pinned = false
      println(" done!")
    }

    val currentVersion = VersionChecker.getCurrentVersion()
    if (currentVersion == targetVersion && force != true) {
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

    val downloadUrl = "${VersionChecker.channelUrl(effectiveChannel)}/$targetVersion/ifed.tar.gz"
    val tempFile = withContext(Dispatchers.IO) {
      Files.createTempFile("ifed-upgrade-", ".tar.gz").toFile()
    }

    try {
      print("Downloading new version...")
      val response = httpClient.get(downloadUrl)
      val bytes = response.readRawBytes()
      tempFile.writeBytes(bytes)
      println(" done! (${bytes.size / 1024} KB)")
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
        installDir.deleteRecursively()
        installDir.mkdirs()
        val extractedDir = File(tempDir, "ifed")
        if (!extractedDir.exists()) {
          throw RuntimeException("Extracted directory not found")
        }

        extractedDir.copyRecursively(installDir)
        File(installDir, "ifed").setExecutable(true)
        File(installDir, "version.txt").writeText(targetVersion)
        println(" done!")

        backupDir.deleteRecursively()
        try {
          val result = ShellCompletions().install()
          println("Shell completions: $result")
        } catch (e: Exception) {
          println("Shell completions: skipped (${e.message})")
        }

        VersionChecker.setChannel(effectiveChannel)
        if (pinned) {
          VersionChecker.disableUpdateCheck()
        } else {
          VersionChecker.enableUpdateCheck()
        }

        VersionChecker.appendVersionHistory(targetVersion)

        println("Upgrade successful!")
        println("New version: $targetVersion")
        println("Version history: ${VersionChecker.versionHistoryFile.absolutePath}")
      } catch (e: Exception) {
        println(" failed!")
        print("Restoring from backup...")
        installDir.deleteRecursively()
        backupDir.copyRecursively(installDir)
        println(" done!")
        throw e
      } finally {
        tempDir.deleteRecursively()
      }
    } catch (e: Exception) {
      println("\nError during upgrade: ${e.message}")
      exitProcess(1)
    } finally {
      tempFile.delete()
      httpClient.close()
    }
  }
}
