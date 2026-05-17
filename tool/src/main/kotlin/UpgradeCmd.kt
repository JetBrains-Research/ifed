package org.jetbrains.ifed.tool

import io.ktor.client.*
import io.ktor.client.engine.cio.*
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.request.*
import io.ktor.client.statement.*
import kotlinx.cli.ArgType
import kotlinx.cli.ExperimentalCli
import kotlinx.cli.Subcommand
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.jetbrains.ifed.engine.pytorch.common.PytorchPaths
import java.io.File
import java.net.SocketTimeoutException
import java.nio.file.Files
import kotlin.io.path.exists
import kotlin.io.path.readText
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
        // Per-attempt cap. The download is retried indefinitely on timeout
        // by [downloadWithRetry], so this is the budget per try, not overall.
        requestTimeout = 300_000  // 5 minutes
      }
    }
  }

  private suspend fun downloadWithRetry(url: String): ByteArray {
    var attempt = 0
    while (true) {
      try {
        val response = httpClient.get(url)
        return response.readRawBytes()
      } catch (e: Exception) {
        if (!isTimeout(e)) throw e
        attempt++
        println()
        println("Warning: download timed out (attempt $attempt). Retrying in ${RETRY_DELAY_MS / 1000}s...")
        delay(RETRY_DELAY_MS)
        print("Downloading new version...")
      }
    }
  }

  private fun isTimeout(e: Throwable): Boolean {
    var cur: Throwable? = e
    while (cur != null) {
      if (cur is HttpRequestTimeoutException || cur is SocketTimeoutException) return true
      val msg = cur.message ?: ""
      if ("timeout" in msg.lowercase()) return true
      cur = cur.cause
    }
    return false
  }

  companion object {
    private const val RETRY_DELAY_MS = 3_000L
  }

  private fun refreshPytorchVenvIfPresent() {
    val home = PytorchPaths.IFED_PYTORCH_HOME ?: return
    val cacheRoot = home.resolve("cache")
    if (!cacheRoot.exists()) return
    val cacheDirs = cacheRoot.toFile().listFiles { f -> f.isDirectory } ?: return
    for (dir in cacheDirs) {
      val sourceFile = dir.toPath().resolve(".source")
      val python = dir.toPath().resolve("bin/python")
      if (!python.exists() || !sourceFile.exists()) continue
      val serverUrl = sourceFile.readText().trim()
      if (serverUrl.isBlank()) continue
      try {
        PytorchVenvCache.ensureCache(dir.name, serverUrl)
      } catch (e: Exception) {
        println("Warning: could not refresh PyTorch cache venv '${dir.name}': ${e.message}")
        println("Run `ifed task env <task-dir>` manually to refresh.")
      }
    }
  }

  override fun execute() = runBlocking {
    // -c sticks: if the user passes -c <chan>, remember it for future `ifed upgrade`
    // invocations. If -c is omitted, fall back to the previously pinned channel
    // (or the default if nothing is pinned yet).
    val pinnedChannel = VersionChecker.getChannel()
    val effectiveChannel = channel ?: pinnedChannel
    val channelChanged = channel != null && channel != pinnedChannel
    if (channelChanged) {
      VersionChecker.setChannel(effectiveChannel)
      println("Switched channel: $pinnedChannel → $effectiveChannel")
    }

    val targetVersion: String
    val pinned: Boolean

    val requestedVersion = version
    if (requestedVersion != null) {
      targetVersion = requestedVersion
      pinned = true
      println("Installing version: $targetVersion (channel: $effectiveChannel)")
    } else {
      print("Checking for updates on channel '$effectiveChannel'...")
      targetVersion = try {
        val body = httpClient.get(VersionChecker.latestUrl(effectiveChannel)).bodyAsText().trim()
        if (!body.matches(Regex("""\d{6}\.[0-9a-f]{8}"""))) {
          println(" failed!")
          println("Error: channel '$effectiveChannel' returned invalid version: $body")
          exitProcess(1)
        }
        body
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
      val bytes = downloadWithRetry(downloadUrl)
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
          // Read the completion file from the newly-installed JAR, NOT the
          // running JVM's classpath (which still has the old JAR loaded).
          val newJar = File(installDir, "ifed.jar")
          val result = ShellCompletions().install(sourceJar = newJar)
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

        refreshPytorchVenvIfPresent()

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
