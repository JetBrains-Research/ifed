package org.jetbrains.ifed.engine.sandbox.isolation.macos

import org.jetbrains.ifed.engine.sandbox.isolation.api.IsolationConfig
import org.jetbrains.ifed.engine.sandbox.isolation.api.ProcessIsolation
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.TimeUnit

class MacOsProcessIsolation(
  private val config: IsolationConfig,
  private val javaHome: Path,
  private val workerTmpDir: Path,
  private val sudoAvailable: () -> Boolean = ::probeSudo,
) : ProcessIsolation {
  private lateinit var profilePath: Path
  private var runAsNobody: Boolean = false

  override fun setup() {
    config.writablePaths.forEach { Files.createDirectories(it) }

    val profile = SandboxProfile.generate(config)
    profilePath = Files.createTempFile(Path.of("/tmp"), "ifed-sandbox-", ".sb")
    Files.writeString(profilePath, profile)

    runAsNobody = sudoAvailable()
    if (runAsNobody) {
      setPermissionsForNobody()
    } else {
      log.warn(
        "Cannot run workers as 'nobody' — sudo is not available or not configured for passwordless access. " +
          "Workers will run as the current user."
      )
    }
  }

  override fun wrapCommand(args: List<String>): List<String> {
    val result = mutableListOf<String>()
    if (runAsNobody) {
      result.addAll(listOf("sudo", "-n", "-u", "nobody"))
    }
    result.addAll(listOf("sandbox-exec", "-f", profilePath.toString()))

    val enriched = args.toMutableList()
    enriched[0] = javaHome.resolve("bin/java").toString()
    enriched.add(1, "-Xmx${config.memoryLimitMb}m")
    enriched.add(1, "-XX:ActiveProcessorCount=${config.cpuLimit}")
    enriched.add(1, "-Djava.io.tmpdir=$workerTmpDir")
    result.addAll(enriched)

    return result
  }

  override fun close() {
    if (::profilePath.isInitialized) {
      try {
        Files.deleteIfExists(profilePath)
      } catch (e: Exception) {
        log.warn("Failed to delete sandbox profile {}: {}", profilePath, e.message)
      }
    }
  }

  private fun setPermissionsForNobody() {
    Files.setPosixFilePermissions(profilePath, PosixFilePermissions.fromString("rw-r--r--"))

    val worldRwx = PosixFilePermissions.fromString("rwxrwxrwx")
    for (dir in config.writablePaths) {
      try {
        if (Files.exists(dir)) {
          Files.setPosixFilePermissions(dir, worldRwx)
        }
      } catch (e: Exception) {
        log.warn("Failed to set permissions on {}: {}", dir, e.message)
      }
    }
  }

  companion object {
    private val log = LoggerFactory.getLogger(MacOsProcessIsolation::class.java)

    internal fun probeSudo(): Boolean {
      return try {
        val process = ProcessBuilder("sudo", "-n", "-u", "nobody", "true")
          .redirectErrorStream(true)
          .start()
        val finished = process.waitFor(5, TimeUnit.SECONDS)
        if (!finished) process.destroyForcibly()
        finished && process.exitValue() == 0
      } catch (_: Exception) {
        false
      }
    }
  }
}
