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
    val workerConfig = config.forWorker(
      javaHome = javaHome,
      systemReadablePaths = systemReadablePaths,
      inputDir = paths.inputDir,
      libDir = paths.libDir,
      outputDir = paths.outputDir,
      socketDir = paths.socketDir,
      tmpDir = paths.tmpDir,
    )

    return MacOsProcessIsolation(config = workerConfig, javaHome = javaHome, tmpDir = paths.tmpDir)
  }
}
