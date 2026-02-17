package org.jetbrains.ifed.engine.sandbox.isolation.macos

import org.jetbrains.ifed.engine.sandbox.isolation.api.ProcessIsolation
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

class MacOsProcessIsolation(
  private val memoryLimit: String,
  private val cpuLimit: Int,
  private val readablePaths: List<Path>,
  private val outputDir: Path,
  private val socketDir: Path,
  private val javaHome: Path,
  private val canRunAsNobody: Boolean,
) : ProcessIsolation {
  private lateinit var profilePath: Path

  override fun setup() {
    val profile = SandboxProfile.generate(javaHome, outputDir, socketDir, readablePaths)
    profilePath = Files.createTempFile(Path.of("/tmp"), "ifed-sandbox-", ".sb")
    Files.writeString(profilePath, profile)

    if (canRunAsNobody) {
      setPermissionsForNobody()
    }
  }

  override fun wrapCommand(jvmArgs: List<String>): List<String> {
    val result = mutableListOf<String>()
    if (canRunAsNobody) {
      result.addAll(listOf("sudo", "-n", "-u", "nobody"))
    }
    result.addAll(listOf("sandbox-exec", "-f", profilePath.toString()))

    val enriched = jvmArgs.toMutableList()
    enriched[0] = javaHome.resolve("bin/java").toString()
    enriched.add(1, "-Xmx$memoryLimit")
    enriched.add(1, "-XX:ActiveProcessorCount=$cpuLimit")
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
    try {
      val worldReadWrite = PosixFilePermissions.fromString("rwxrwxrwx")

      if (Files.exists(outputDir)) {
        Files.setPosixFilePermissions(outputDir, worldReadWrite)
      }

      if (Files.exists(socketDir)) {
        Files.setPosixFilePermissions(socketDir, worldReadWrite)
      }

      Files.setPosixFilePermissions(profilePath, PosixFilePermissions.fromString("rw-r--r--"))
    } catch (e: Exception) {
      log.warn("Failed to set permissions for nobody user: {}", e.message)
    }
  }

  companion object {
    private val log = LoggerFactory.getLogger(MacOsProcessIsolation::class.java)
  }
}
