package org.jetbrains.ifed.engine.sandbox.isolation.macos

import org.jetbrains.ifed.engine.sandbox.isolation.api.IsolationConfig
import org.jetbrains.ifed.engine.sandbox.isolation.api.ProcessIsolation
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.TimeUnit
import kotlin.io.path.writeText

class MacOsProcessIsolation(
  private val config: IsolationConfig,
  private val javaHome: Path,
  private val tmpDir: Path,
) : ProcessIsolation {
  private val profilePath = Files.createTempFile(Path.of("/tmp"), "ifed-sandbox-", ".sb") // todo: move to worker dir

  override fun setup() {
    config.writablePaths.forEach { Files.createDirectories(it) }
    Files.setPosixFilePermissions(profilePath, PosixFilePermissions.fromString("rw-r--r--"))
    profilePath.writeText(SandboxProfile.generate(config))
  }

  override fun javaCommand(args: List<String>) = listOf(
    "sandbox-exec", "-f", profilePath.toString(),
    javaHome.resolve("bin/java").toString(),
    "-Xmx${config.memoryLimitMb}m",
    "-XX:ActiveProcessorCount=${config.cpuLimit}",
    "-Djava.io.tmpdir=$tmpDir"
  ) + args


  override fun close() {
    try {
      Files.deleteIfExists(profilePath)
    } catch (e: Exception) {
      log.warn("Failed to delete sandbox profile {}: {}", profilePath, e.message)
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
