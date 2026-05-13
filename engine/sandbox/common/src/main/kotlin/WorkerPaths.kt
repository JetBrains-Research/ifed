package org.jetbrains.ifed.engine.sandbox.common

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.io.path.exists
import kotlin.io.path.forEachDirectoryEntry

class WorkerPaths(workerId: String) {
  companion object {
    private val WORKER_ID_PATTERN = Regex("[a-zA-Z0-9_-]+")
  }

  init {
    require(workerId.matches(WORKER_ID_PATTERN)) { "workerId must be alphanumeric: $workerId" }
  }

  val workDir: Path = Path.of("/tmp/ifed-worker-$workerId")
  val tmpDir: Path = workDir.resolve("tmp")
  val inputDir: Path = workDir.resolve("input")
  val outputDir: Path = workDir.resolve("output")
  val socketDir: Path = workDir.resolve("sockets")
  val libDir: Path = workDir.resolve("lib")
  val envDir: Path = workDir.resolve("env")
  val socketPath: Path = socketDir.resolve("worker.sock")
  val readyPath: Path = socketDir.resolve("ready")

  private val dirs = listOf(tmpDir, inputDir, outputDir, socketDir)
  private val allDirs = dirs + listOf(libDir, envDir)
  fun create() {
    val rwx = PosixFilePermissions.fromString("rwx------")
    Files.createDirectories(workDir, PosixFilePermissions.asFileAttribute(rwx))
    allDirs.forEach {
      it.toFile().mkdirs()
      Files.setPosixFilePermissions(it, rwx)
    }
  }

  @OptIn(ExperimentalPathApi::class)
  fun cleanup() = dirs.forEach { dir ->
    if (dir.exists() && dir != socketDir) {
      dir.forEachDirectoryEntry { it.deleteRecursively() }
    }
  }

  @OptIn(ExperimentalPathApi::class)
  fun delete() = workDir.deleteRecursively()
}
