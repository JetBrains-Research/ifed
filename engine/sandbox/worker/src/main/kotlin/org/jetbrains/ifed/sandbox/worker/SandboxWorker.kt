package org.jetbrains.ifed.sandbox.worker

import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder
import kotlinx.cli.ArgParser
import kotlinx.cli.ArgType
import kotlinx.cli.ExperimentalCli
import kotlinx.cli.required
import org.slf4j.LoggerFactory
import java.net.BindException
import java.net.InetSocketAddress
import java.nio.file.Paths
import kotlin.system.exitProcess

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
    description = "gRPC server port"
  ).required()

  parser.parse(args)
  val workDir = Paths.get(workDirArg)
  val server = NettyServerBuilder.forAddress(InetSocketAddress("127.0.0.1", port))
    .addService(SandboxServiceImpl(workDir))
    .build()

  try {
    server.start()
    log.info("Sandbox worker started on port ${server.port}")
    server.awaitTermination()
  } catch (e: Exception) {
    var current: Throwable? = e
    while (current != null) {
      if (current is BindException) {
        log.error("Port $port is already in use: ${current.message}")
        exitProcess(2)
      }
      current = current.cause
    }
    throw e
  }
}
