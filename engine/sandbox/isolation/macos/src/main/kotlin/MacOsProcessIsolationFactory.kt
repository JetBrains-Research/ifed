package org.jetbrains.ifed.engine.sandbox.isolation.macos

import org.jetbrains.ifed.engine.sandbox.common.WorkerPaths
import org.jetbrains.ifed.engine.sandbox.isolation.api.IsolationConfig
import org.jetbrains.ifed.engine.sandbox.isolation.api.ProcessIsolation
import org.jetbrains.ifed.engine.sandbox.isolation.api.ProcessIsolationFactory
import java.nio.file.Path

class MacOsProcessIsolationFactory(
  private val config: IsolationConfig,
  private val paths: WorkerPaths,
) : ProcessIsolationFactory {
  private val javaHome: Path = Path.of(System.getProperty("java.home"))
  private val systemPaths: List<Path> = listOf(
    javaHome,
    Path.of(System.getProperty("java.io.tmpdir")).parent,
    Path.of("/private/tmp"),
    Path.of("/System"),
  )

  override fun create(workerId: String): ProcessIsolation {
    val workDir = paths.workDir(workerId)
    val outputDir = paths.outputDir(workerId)
    val tmpDir = paths.tmpDir()
    val workerTmpDir = tmpDir.resolve("$workerId-tmp")
    val workerConfig = config.copy(
      readablePaths = systemPaths + config.readablePaths + listOf(workDir),
      writablePaths = config.writablePaths + listOf(outputDir, tmpDir, workerTmpDir),
      executablePaths = config.executablePaths + listOf(javaHome.resolve("bin/java")),
    )

    return MacOsProcessIsolation(
      config = workerConfig,
      javaHome = javaHome,
      workerTmpDir = workerTmpDir,
    )
  }
}
