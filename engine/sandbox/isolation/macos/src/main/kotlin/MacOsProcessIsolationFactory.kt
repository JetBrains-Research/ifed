package org.jetbrains.ifed.engine.sandbox.isolation.macos

import org.jetbrains.ifed.engine.sandbox.common.WorkerPaths
import org.jetbrains.ifed.engine.sandbox.isolation.api.IsolationConfig
import org.jetbrains.ifed.engine.sandbox.isolation.api.ProcessIsolation
import org.jetbrains.ifed.engine.sandbox.isolation.api.ProcessIsolationFactory
import java.nio.file.Path

class MacOsProcessIsolationFactory(
  private val config: IsolationConfig,
) : ProcessIsolationFactory {
  private val javaHome: Path = Path.of(System.getProperty("java.home"))
  private val systemReadablePaths: List<Path> = listOf(
    javaHome,
    Path.of(System.getProperty("java.io.tmpdir")).parent,
    Path.of("/private/tmp"),
    Path.of("/System"),
  )

  override fun create(workerId: String): ProcessIsolation {
    val paths = WorkerPaths(workerId)
    val workerTmpDir = paths.workDir.resolve("tmp")
    val workerConfig = config.copy(
      readablePaths = systemReadablePaths + config.readablePaths + listOf(paths.workDir),
      writablePaths = config.writablePaths + listOf(paths.outputDir, paths.socketDir, workerTmpDir),
      executablePaths = config.executablePaths + listOf(javaHome.resolve("bin/java")),
    )

    return MacOsProcessIsolation(
      config = workerConfig,
      javaHome = javaHome,
      workerTmpDir = workerTmpDir,
    )
  }
}
