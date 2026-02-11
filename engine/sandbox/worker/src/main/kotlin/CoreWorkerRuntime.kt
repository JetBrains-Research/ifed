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

class WorkerTransport {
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
    log.info("Shutting down sandbox worker, removing socket file")
    server.shutdown()
    Files.deleteIfExists(socketPath)
  }

  override suspend fun wait() = server.awaitTermination()
  override suspend fun alive() = server.isTerminated.not()
}
