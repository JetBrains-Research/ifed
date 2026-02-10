package org.jetbrains.ifed.sandbox.worker

import io.grpc.netty.NettyServerBuilder
import io.netty.channel.EventLoopGroup
import io.netty.channel.ServerChannel
import io.netty.channel.epoll.EpollEventLoopGroup
import io.netty.channel.epoll.EpollServerDomainSocketChannel
import io.netty.channel.kqueue.KQueueEventLoopGroup
import io.netty.channel.kqueue.KQueueServerDomainSocketChannel
import io.netty.channel.unix.DomainSocketAddress
import kotlinx.cli.ArgParser
import kotlinx.cli.ArgType
import kotlinx.cli.ExperimentalCli
import kotlinx.cli.required
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Paths
import kotlin.system.exitProcess

/**
 * Returns the appropriate EventLoopGroup and ServerChannel class for Unix domain sockets
 * based on the current operating system.
 * - macOS: Uses KQueue
 * - Linux: Uses Epoll
 */
private fun createDomainSocketTransport(): Pair<EventLoopGroup, Class<out ServerChannel>> {
  val osName = System.getProperty("os.name").lowercase()
  return when {
    osName.contains("mac") || osName.contains("darwin") -> {
      KQueueEventLoopGroup() to KQueueServerDomainSocketChannel::class.java
    }
    osName.contains("linux") -> {
      EpollEventLoopGroup() to EpollServerDomainSocketChannel::class.java
    }
    else -> throw UnsupportedOperationException(
      "Unix domain sockets are not supported on this platform: $osName"
    )
  }
}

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

  val socketPath by parser.option(
    ArgType.String,
    fullName = "socket",
    shortName = "s",
    description = "Unix domain socket path"
  ).required()

  parser.parse(args)
  val workDir = Paths.get(workDirArg)
  val socketFile = Paths.get(socketPath)

  // Clean up any existing socket file
  Files.deleteIfExists(socketFile)

  val (eventLoopGroup, channelType) = createDomainSocketTransport()
  val server = NettyServerBuilder.forAddress(DomainSocketAddress(socketFile.toFile()))
    .channelType(channelType)
    .bossEventLoopGroup(eventLoopGroup)
    .workerEventLoopGroup(eventLoopGroup)
    .addService(SandboxServiceImpl(workDir))
    .build()

  // Ensure socket file is deleted on shutdown
  Runtime.getRuntime().addShutdownHook(Thread {
    log.info("Shutting down sandbox worker, removing socket file")
    server.shutdown()
    Files.deleteIfExists(socketFile)
  })

  try {
    server.start()
    log.info("Sandbox worker started on Unix socket: $socketPath")
    server.awaitTermination()
  } catch (e: Exception) {
    log.error("Failed to start sandbox worker: ${e.message}", e)
    Files.deleteIfExists(socketFile)
    exitProcess(1)
  }
}
