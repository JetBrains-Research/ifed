package org.jetbrains.ifed.engine.sandbox.agent.service

import kotlinx.cli.ArgParser
import kotlinx.cli.ArgType
import kotlinx.cli.ExperimentalCli
import kotlinx.cli.required
import kotlinx.coroutines.coroutineScope
import org.jetbrains.ifed.dataset.chronicleQueue.ChronicleQueueDatasetStorage
import org.jetbrains.ifed.dataset.chronicleQueue.ChronicleQueueDatasetStorageContext
import org.jetbrains.ifed.engine.sandbox.common.OsPlatform
import org.jetbrains.ifed.engine.sandbox.isolation.linux.LinuxWorkerHardening
import org.jetbrains.ifed.engine.sandbox.isolation.macos.MacOsWorkerHardening
import org.jetbrains.ifed.engine.sandbox.worker.workerMain
import java.nio.file.Path

@OptIn(ExperimentalCli::class)
suspend fun main(args: Array<String>): Unit = coroutineScope {
  val parser = ArgParser("agent-sandbox-worker")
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

  val datasetDir by parser.option(
    ArgType.String,
    fullName = "dataset-dir",
    description = "Path to dataset storage directory"
  ).required()

  val depsDir by parser.option(
    ArgType.String,
    fullName = "deps-dir",
    description = "Path to resolved dependencies directory"
  ).required()

  val preprocCacheDir by parser.option(
    ArgType.String,
    fullName = "preproc-cache-dir",
    description = "Path to preprocess() output cache directory (used by PyTorch engine when plan has preprocess_cache=true)"
  ).required()

  parser.parse(args)

  val datasets = ChronicleQueueDatasetStorage(ChronicleQueueDatasetStorageContext(Path.of(datasetDir)))
  val service = AgentEngineService(datasets, Path.of(depsDir), Path.of(preprocCacheDir))
  val hardening = when (OsPlatform.current) {
    OsPlatform.LINUX -> LinuxWorkerHardening()
    else -> MacOsWorkerHardening()
  }
  workerMain(
    name = "org.jetbrains.ifed.engine.sandbox.agent.service.main",
    socketPath = socketPath,
    readyPath = readyPath,
    workerId = workerId,
    service = service,
    hardening = hardening,
    scope = this,
  )
}
