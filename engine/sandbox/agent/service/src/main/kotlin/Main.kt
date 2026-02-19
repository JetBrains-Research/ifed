package org.jetbrains.ifed.engine.sandbox.agent.service

import kotlinx.cli.ArgParser
import kotlinx.cli.ArgType
import kotlinx.cli.ExperimentalCli
import kotlinx.cli.required
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.selects.select
import org.jetbrains.ifed.dataset.chronicleQueue.ChronicleQueueDatasetStorage
import org.jetbrains.ifed.dataset.chronicleQueue.ChronicleQueueDatasetStorageContext
import org.jetbrains.ifed.engine.sandbox.worker.CoreWorkerRuntime
import org.slf4j.LoggerFactory
import java.nio.file.Path
import kotlin.system.exitProcess

@OptIn(ExperimentalCli::class)
suspend fun main(args: Array<String>): Unit = coroutineScope {
  val log = LoggerFactory.getLogger("AgentSandboxWorker")
  log.info("Starting agent sandbox worker")
  val parser = ArgParser("agent-sandbox-worker")
  val socketPath by parser.option(
    ArgType.String,
    fullName = "socket",
    description = "Unix domain socket path"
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

  parser.parse(args)
  val datasets = ChronicleQueueDatasetStorage(ChronicleQueueDatasetStorageContext(Path.of(datasetDir)))
  val service = AgentEngineService(datasets)
  val core = CoreWorkerRuntime(Path.of(socketPath), workerId, service)
  val shutdown = CompletableDeferred<Unit>()
  Runtime.getRuntime().addShutdownHook(Thread { shutdown.complete(Unit) })
  try {
    core.start()
    val waiting = async { core.wait() }
    select {
      shutdown.onAwait { waiting.cancel() }
      waiting.onJoin { }
    }
  } catch (e: Exception) {
    log.error("Failed to start agent sandbox worker: ${e.message}", e)
    exitProcess(1)
  } finally {
    core.stop()
  }
}
