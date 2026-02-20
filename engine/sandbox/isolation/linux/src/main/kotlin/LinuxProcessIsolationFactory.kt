package org.jetbrains.ifed.engine.sandbox.isolation.linux

import org.jetbrains.ifed.engine.sandbox.common.WorkerPaths
import org.jetbrains.ifed.engine.sandbox.isolation.api.IsolationConfig
import org.jetbrains.ifed.engine.sandbox.isolation.api.ProcessIsolation
import org.jetbrains.ifed.engine.sandbox.isolation.api.ProcessIsolationFactory
import java.nio.file.Path
import kotlin.io.path.exists

class LinuxProcessIsolationFactory(
  private val config: IsolationConfig,
) : ProcessIsolationFactory {
  private val javaHome: Path = Path.of(System.getProperty("java.home"))
  private val systemReadablePaths: List<Path> = listOfNotNull(
    javaHome,
    Path.of("/lib").takeIf { it.exists() },
    Path.of("/lib64").takeIf { it.exists() },
    Path.of("/usr/lib").takeIf { it.exists() },
    Path.of("/usr/lib64").takeIf { it.exists() },
    Path.of("/etc/ld.so.cache").takeIf { it.exists() },
    Path.of("/etc/localtime").takeIf { it.exists() },
    Path.of("/usr/share/zoneinfo").takeIf { it.exists() },
  )

  override fun create(workerId: String): ProcessIsolation {
    val paths = WorkerPaths(workerId)
    val rootDir = paths.workDir.resolve("root")
    val workerConfig = config.copy(
      readablePaths = systemReadablePaths + config.readablePaths + listOf(paths.inputDir),
      writablePaths = config.writablePaths + listOf(paths.outputDir, paths.socketDir, paths.tmpDir),
      executablePaths = config.executablePaths + listOf(javaHome.resolve("bin/java")),
    )

    return LinuxProcessIsolation(
      config = workerConfig,
      javaHome = javaHome,
      tmpDir = paths.tmpDir,
      rootDir = rootDir,
    )
  }
}
