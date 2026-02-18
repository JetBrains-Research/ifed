package org.jetbrains.ifed.engine.sandbox.common

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.io.path.exists

class WorkerPaths(workerId: String) {
  val workDir: Path = Path.of("/tmp/ifed-worker-$workerId")
  val tmpDir: Path = workDir.resolve("tmp")
  val inputDir: Path = workDir.resolve("input")
  val outputDir: Path = workDir.resolve("output")
  val socketDir: Path = workDir.resolve("sockets")
  val socketPath: Path = socketDir.resolve("worker.sock")

  private val dirs = listOf(tmpDir, inputDir, outputDir, socketDir)
  fun create() {
    val arwx = PosixFilePermissions.fromString("rwxrwxrwx")
    dirs.forEach {
      it.toFile().mkdirs()
      Files.setPosixFilePermissions(it, arwx)
    }
  }

  @OptIn(ExperimentalPathApi::class)
  fun cleanup() = dirs.forEach { dir ->
    if (dir.exists()) {
      dir.forEach { it.deleteRecursively() }
    }
  }

  @OptIn(ExperimentalPathApi::class)
  fun delete() = dirs.forEach { it.deleteRecursively() }
}
