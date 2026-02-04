package org.jetbrains.ifed.sandbox.worker

import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder
import kotlinx.cli.*
import org.slf4j.LoggerFactory
import java.nio.file.Paths

@OptIn(ExperimentalCli::class)
fun main(args: Array<String>) {
  val log = LoggerFactory.getLogger("SandboxWorker::class.java")
  log.info("Starting sandbox worker")
  val parser = ArgParser("sandbox-worker")
  val workDirArg by parser.option(
    ArgType.String,
    fullName = "work-dir",
    shortName = "w",
    description = "Working directory for sandbox operations (required)"
  ).required()

  val port by parser.option(
    ArgType.Int,
    fullName = "port",
    shortName = "p",
    description = "gRPC server port (0 = random)"
  ).default(0)

  parser.parse(args)
  val workDir = Paths.get(workDirArg)
  val server = NettyServerBuilder.forPort(port)
    .addService(SandboxServiceImpl(workDir))
    .build()

  server.start()
  server.awaitTermination()
  log.info("Sandbox worker stopped")
}
