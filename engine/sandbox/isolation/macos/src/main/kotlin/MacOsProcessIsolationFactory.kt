package org.jetbrains.ifed.engine.sandbox.isolation.macos

import org.jetbrains.ifed.engine.sandbox.common.WorkerPaths
import org.jetbrains.ifed.engine.sandbox.isolation.api.ProcessIsolation
import org.jetbrains.ifed.engine.sandbox.isolation.api.ProcessIsolationFactory
import org.slf4j.LoggerFactory
import java.nio.file.Path
import java.util.concurrent.TimeUnit

class MacOsProcessIsolationFactory(
  private val memoryLimit: String,
  private val cpuLimit: Int,
  private val readablePaths: List<Path>,
  private val paths: WorkerPaths,
) : ProcessIsolationFactory {
  private val javaHome: Path = Path.of(System.getProperty("java.home"))
  private val canRunAsNobody: Boolean by lazy { detectNobodyAccess() }

  override fun create(workerId: String): ProcessIsolation {
    return MacOsProcessIsolation(
      memoryLimit = memoryLimit,
      cpuLimit = cpuLimit,
      readablePaths = readablePaths,
      outputDir = paths.outputDir(workerId),
      socketDir = paths.socketDir(),
      javaHome = javaHome,
      canRunAsNobody = canRunAsNobody,
    )
  }

  private fun detectNobodyAccess(): Boolean {
    return try {
      val process = ProcessBuilder("sudo", "-n", "-u", "nobody", "true")
        .redirectErrorStream(true)
        .start()
      val finished = process.waitFor(5, TimeUnit.SECONDS)
      finished && process.exitValue() == 0
    } catch (e: Exception) {
      log.debug("Cannot switch to nobody user: {}", e.message)
      false
    }
  }

  companion object {
    private val log = LoggerFactory.getLogger(MacOsProcessIsolationFactory::class.java)
  }
}
