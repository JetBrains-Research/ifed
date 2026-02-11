import io.grpc.netty.NettyServerBuilder
import io.netty.channel.unix.DomainSocketAddress
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.ifed.engine.sandbox.transport.WorkerTransport
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class CoreWorkerRuntime(
  private val workDir: Path,
  private val socketPath: Path,
  override val workerId: String
) : WorkerRuntime {
  companion object {
    private val log = LoggerFactory.getLogger(CoreWorkerRuntime::class.java)
  }

  init {
    require(Files.isDirectory(workDir)) { "Work directory '$workDir' does not exist or is not a directory" }
  }

  private val transport = WorkerTransport()
  private val stopping = AtomicBoolean(false)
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
      log.info("Worker $workerId: started on Unix socket: $socketPath")
      return@withContext socketPath
    } catch (e: Exception) {
      log.error("Worker $workerId: failed to start: ${e.message}", e)
      Files.deleteIfExists(socketPath)
      throw e
    }
  }

  override suspend fun stop(): Unit = withContext(Dispatchers.IO) {
    if (!stopping.compareAndSet(false, true)) return@withContext
    log.info("Worker $workerId: shutting down")
    try {
      server.shutdown()
      if (!server.awaitTermination(5, TimeUnit.SECONDS)) {
        log.warn("Worker $workerId: server did not terminate in time, forcing shutdown")
        server.shutdownNow()
      }
    } catch (e: Exception) {
      log.warn("Worker $workerId: error shutting down server: ${e.message}")
      server.shutdownNow()
    }

    transport.close()
    try {
      Files.deleteIfExists(socketPath)
    } catch (e: Exception) {
      log.warn("Worker $workerId: error deleting socket file: ${e.message}")
    }

    log.info("Worker $workerId: stopped")
  }

  override suspend fun wait() = withContext(Dispatchers.IO) {
    server.awaitTermination()
  }

  override fun alive() = !server.isShutdown
}
