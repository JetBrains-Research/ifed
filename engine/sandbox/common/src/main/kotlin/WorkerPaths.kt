package org.jetbrains.ifed.engine.sandbox.common

import java.nio.file.Path

class WorkerPaths {
  private val seed = System.currentTimeMillis()
  private val baseDir: Path = Path.of("/tmp/ifed-worker-$seed")

  fun workDir(workerId: String): Path = baseDir.resolve(workerId)
  fun inputDir(workerId: String): Path = workDir(workerId).resolve("input")
  fun outputDir(workerId: String): Path = workDir(workerId).resolve("output")

  fun tmpDir(): Path = baseDir
  fun socketPath(workerId: String): Path = baseDir.resolve("$workerId.sock")

  fun setup() {
    cleanup()
    baseDir.toFile().mkdirs()
  }

  fun cleanup() {
    baseDir.toFile().deleteRecursively()
  }
}
