package org.jetbrains.ifed.engine.sandbox.common

import java.nio.file.Path
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.io.path.exists

class WorkerPaths(workerId: String) {
  val workDir: Path = Path.of("/tmp/ifed-worker-$workerId")
  val homeDir: Path = workDir.resolve("home")
  val tmpDir: Path = workDir.resolve("tmp") // todo: can be combined with tmp
  val inputDir: Path = workDir.resolve("input")
  val outputDir: Path = workDir.resolve("output")
  val socketDir: Path = workDir.resolve("sockets")
  val socketPath: Path = socketDir.resolve("worker.sock")

  private val dirs = listOf(homeDir, tmpDir, inputDir, outputDir, socketDir)
  fun create() = dirs.forEach { it.toFile().mkdirs() }

  @OptIn(ExperimentalPathApi::class)
  fun cleanup() = dirs.forEach { dir ->
    if (dir.exists()) {
      dir.forEach { it.deleteRecursively() }
    }
  }

  @OptIn(ExperimentalPathApi::class)
  fun delete() = dirs.forEach { it.deleteRecursively() }
}
