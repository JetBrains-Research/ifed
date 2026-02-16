package org.jetbrains.ifed.engine.sandbox.server.service

import kotlinx.cli.ArgParser
import kotlinx.cli.ArgType
import kotlinx.cli.ExperimentalCli
import kotlinx.cli.required
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.selects.select
import org.jetbrains.ifed.engine.sandbox.worker.CoreWorkerRuntime
import org.slf4j.LoggerFactory
import java.nio.file.Path
import kotlin.system.exitProcess

@OptIn(ExperimentalCli::class)
suspend fun main(args: Array<String>): Unit = coroutineScope {
  val log = LoggerFactory.getLogger("SandboxWorker::class.java")
  log.info("Starting sandbox worker")
  val parser = ArgParser("sandbox-worker")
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

  val tffBatchSize by parser.option(
    ArgType.Int,
    fullName = "tff-batch-size",
    description = "TFF aggregation batch size"
  ).required()

  parser.parse(args)
  val service = ServerEngineService(tffBatchSize)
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
    log.error("Failed to start sandbox worker: ${e.message}", e)
    exitProcess(1)
  } finally {
    core.stop()
  }
}
