package org.jetbrains.ifed.engine.sandbox.common

import java.nio.file.Path

class WorkerPaths(workerId: String) {
  val workDir: Path = Path.of("/tmp/ifed-worker-$workerId")
  val inputDir: Path = workDir.resolve("input")
  val outputDir: Path = workDir.resolve("output")
  val socketDir: Path = workDir.resolve("sockets")
  val socketPath: Path = socketDir.resolve("transport.sock")
}
