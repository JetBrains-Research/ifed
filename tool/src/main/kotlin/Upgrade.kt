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
class Upgrade : Subcommand("upgrade", "Download and install the latest version of ifed") {
  private val force by option(
    ArgType.Boolean,
    fullName = "force",
    shortName = "f",
    description = "Force upgrade even if already on latest version"
  )

  private val httpClient = HttpClient(CIO) {
    engine {
      requestTimeout = 60000
    }
  }

  override fun execute() = runBlocking {
    val currentVersion = VersionChecker.getCurrentVersion()
    println("Current version: $currentVersion")
    print("Checking for updates...")
    val latestVersion = try {
      httpClient.get(VersionChecker.LATEST_URL).bodyAsText().trim()
    } catch (e: Exception) {
      println(" failed!")
      println("Error: Unable to check for updates: ${e.message}")
      exitProcess(1)
    }
    
    println(" done!")
    if (currentVersion == latestVersion && force != true) {
      println("You are already on the latest version: $latestVersion")
      return@runBlocking
    }

    if (force == true && currentVersion == latestVersion) {
      println("Forcing reinstall of version: $latestVersion")
    } else {
      println("New version available: $latestVersion")
    }

    val installDir = File(System.getProperty("user.home"), ".local/ifed")
    if (!installDir.exists()) {
      println("Error: ifed installation directory not found at: $installDir")
      println("Please run the installation script first")
      exitProcess(1)
    }

    val downloadUrl = "${VersionChecker.BASE_URL}/$latestVersion/ifed.tar.gz"
    val tempFile = withContext(Dispatchers.IO) {
      Files.createTempFile("ifed-upgrade-", ".tar.gz").toFile()
    }

    try {
      print("Downloading new version...")
      val response = httpClient.get(downloadUrl)
      val bytes = response.readRawBytes()
      tempFile.writeBytes(bytes)
      println(" done! (${bytes.size / 1024} KB)")

      // Create temporary directory for extraction
      val tempDir = withContext(Dispatchers.IO) {
        Files.createTempDirectory("ifed-upgrade-").toFile()
      }

      print("Extracting...")
      val extractProcess = ProcessBuilder("tar", "-xzf", tempFile.absolutePath, "-C", tempDir.absolutePath)
        .start()
      val exitCode = extractProcess.waitFor()
      if (exitCode != 0) {
        throw RuntimeException("Failed to extract archive (exit code: $exitCode)")
      }
      println(" done!")

      // Backup current installation
      val backupDir = File(installDir.parentFile, "ifed-backup-${System.currentTimeMillis()}")
      print("Creating backup...")
      installDir.copyRecursively(backupDir)
      println(" done!")

      try {
        print("Installing new version...")

        // Remove old installation
        installDir.deleteRecursively()
        installDir.mkdirs()

        // Move new files
        val extractedDir = File(tempDir, "ifed")
        if (!extractedDir.exists()) {
          throw RuntimeException("Extracted directory not found")
        }

        extractedDir.copyRecursively(installDir, overwrite = true)

        // Make ifed executable
        File(installDir, "ifed").setExecutable(true)

        println(" done!")

        // Clean up backup
        backupDir.deleteRecursively()

        println("\nUpgrade successful!")
        println("New version: $latestVersion")

      } catch (e: Exception) {
        // Restore from backup on failure
        println(" failed!")
        print("Restoring from backup...")
        installDir.deleteRecursively()
        backupDir.copyRecursively(installDir)
        println(" done!")
        throw e
      } finally {
        // Clean up temp files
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
