package org.jetbrains.ifed.engine.sandbox.server.service

import kotlinx.cli.ArgParser
import kotlinx.cli.ArgType
import kotlinx.cli.ExperimentalCli
import kotlinx.cli.required
import kotlinx.coroutines.coroutineScope
import org.jetbrains.ifed.engine.sandbox.common.OsPlatform
import java.nio.file.Path
import org.jetbrains.ifed.engine.sandbox.isolation.linux.LinuxWorkerHardening
import org.jetbrains.ifed.engine.sandbox.isolation.macos.MacOsWorkerHardening
import org.jetbrains.ifed.engine.sandbox.worker.workerMain

@OptIn(ExperimentalCli::class)
suspend fun main(args: Array<String>): Unit = coroutineScope {
  val parser = ArgParser("sandbox-worker")
  val socketPath by parser.option(
    ArgType.String,
    fullName = "socket",
    description = "Unix domain socket path"
  ).required()

  val readyPath by parser.option(
    ArgType.String,
    fullName = "ready",
    description = "Ready signal file path"
  ).required()

  val workerId by parser.option(
    ArgType.String,
    fullName = "id",
    description = "Worker ID"
  ).required()

  val tffBatchSize by parser.option(
    ArgType.Int,
    fullName = "tff-batch-size",
    description = "TFF aggregation batch size"
  ).required()

  val venvDir by parser.option(
    ArgType.String,
    fullName = "venv-dir",
    description = "Python venv directory for PyTorch server engine"
  )

  parser.parse(args)
  val pytorchVenvPath = venvDir?.let { Path.of(it) }
  val service = ServerEngineService(tffBatchSize, pytorchVenvPath)
  service.start()
  val hardening = when (OsPlatform.current) {
    OsPlatform.LINUX -> LinuxWorkerHardening()
    else -> MacOsWorkerHardening()
  }
  workerMain(
    name = "org.jetbrains.ifed.engine.sandbox.server.service.main",
    socketPath = socketPath,
    readyPath = readyPath,
    workerId = workerId,
    service = service,
    hardening = hardening,
    scope = this,
  )
}
