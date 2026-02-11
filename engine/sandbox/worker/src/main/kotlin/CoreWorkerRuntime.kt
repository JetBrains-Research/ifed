import io.grpc.netty.NettyServerBuilder
import io.netty.channel.EventLoopGroup
import io.netty.channel.ServerChannel
import io.netty.channel.epoll.EpollEventLoopGroup
import io.netty.channel.epoll.EpollServerDomainSocketChannel
import io.netty.channel.kqueue.KQueueEventLoopGroup
import io.netty.channel.kqueue.KQueueServerDomainSocketChannel
import io.netty.channel.unix.DomainSocketAddress
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

class WorkerTransport : AutoCloseable {
  companion object {
    private val log = LoggerFactory.getLogger(WorkerTransport::class.java)
  }

  val eventLoopGroup: EventLoopGroup
  val channelType: Class<out ServerChannel>

  init {
    val osName = System.getProperty("os.name").lowercase()
    if (osName.contains("mac") || osName.contains("darwin")) {
      eventLoopGroup = KQueueEventLoopGroup()
      channelType = KQueueServerDomainSocketChannel::class.java
    } else if (osName.contains("linux")) {
      eventLoopGroup = EpollEventLoopGroup()
      channelType = EpollServerDomainSocketChannel::class.java
    } else {
      throw UnsupportedOperationException("Unix domain sockets are not supported on this platform: $osName")
    }
  }

  override fun close() {
    try {
      eventLoopGroup.shutdownGracefully(0, 2, TimeUnit.SECONDS).sync()
    } catch (e: Exception) {
      log.warn("Error shutting down event loop group: ${e.message}")
    }
  }
}

class CoreWorkerRuntime(val workDir: Path) : WorkerRuntime {
  companion object {
    private val log = LoggerFactory.getLogger(CoreWorkerRuntime::class.java)
  }

  init {
    require(Files.isDirectory(workDir)) { "Work directory '$workDir' does not exist or is not a directory" }
  }

  private val transport = WorkerTransport()
  private val socketPath = workDir.resolve("worker.sock")
  private val server = NettyServerBuilder.forAddress(DomainSocketAddress(socketPath.toFile()))
    .channelType(transport.channelType)
    .bossEventLoopGroup(transport.eventLoopGroup)
    .workerEventLoopGroup(transport.eventLoopGroup)
    .addService(SandboxServiceImpl(workDir))
    .build()

  override suspend fun start(): Path = withContext(Dispatchers.IO) {
    try {
      Files.deleteIfExists(socketPath)
      server.start()
      log.info("Sandbox worker started on Unix socket: $socketPath")
      return@withContext socketPath
    } catch (e: Exception) {
      log.error("Failed to start sandbox worker: ${e.message}", e)
      Files.deleteIfExists(socketPath)
      throw e
    }
  }

  override suspend fun stop(): Unit = withContext(Dispatchers.IO) {
    if (server.isShutdown) return@withContext
    log.info("Shutting down sandbox worker")
    try {
      server.shutdown()
      if (!server.awaitTermination(5, TimeUnit.SECONDS)) {
        log.warn("Server did not terminate in time, forcing shutdown")
        server.shutdownNow()
      }
    } catch (e: Exception) {
      log.warn("Error shutting down server: ${e.message}")
      server.shutdownNow()
    }

    transport.close()
    try {
      Files.deleteIfExists(socketPath)
    } catch (e: Exception) {
      log.warn("Error deleting socket file: ${e.message}")
    }

    log.info("Sandbox worker stopped")
  }

  override suspend fun wait() = withContext(Dispatchers.IO) {
    server.awaitTermination()
  }

  override suspend fun alive() = !server.isShutdown
}
