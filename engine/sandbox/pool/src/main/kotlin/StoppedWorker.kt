import com.google.common.io.MoreFiles.deleteRecursively
import io.grpc.ManagedChannel
import io.grpc.netty.NettyChannelBuilder
import io.netty.channel.Channel
import io.netty.channel.EventLoopGroup
import io.netty.channel.epoll.EpollDomainSocketChannel
import io.netty.channel.epoll.EpollEventLoopGroup
import io.netty.channel.kqueue.KQueueDomainSocketChannel
import io.netty.channel.kqueue.KQueueEventLoopGroup
import io.netty.channel.unix.DomainSocketAddress
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.jetbrains.ifed.sandbox.SandboxEngineGrpcKt
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.util.*

private fun getTransport(): Pair<EventLoopGroup, Class<out Channel>> {
  val osName = System.getProperty("os.name").lowercase()
  return when {
    osName.contains("mac") || osName.contains("darwin") -> {
      KQueueEventLoopGroup() to KQueueDomainSocketChannel::class.java
    }

    osName.contains("linux") -> {
      EpollEventLoopGroup() to EpollDomainSocketChannel::class.java
    }

    else -> throw UnsupportedOperationException(
      "Unix domain sockets are not supported on this platform: $osName"
    )
  }
}

private fun makeChannel(socketPath: Path): ManagedChannel {
  val (eventLoopGroup, channelType) = getTransport()
  return NettyChannelBuilder.forAddress(DomainSocketAddress(socketPath.toFile()))
    .eventLoopGroup(eventLoopGroup)
    .channelType(channelType)
    .usePlaintext()
    .build()
}

class StoppedWorker(
  val workerId: String = UUID.randomUUID().toString()
) {
  companion object {
    private val log = LoggerFactory.getLogger(StoppedWorker::class.java)
  }

  // todo: abstract process runner
  suspend fun run(baseDir: Path, jarPath: Path): RunningWorker {
    val homeDir = baseDir.resolve("worker-$workerId")
    deleteRecursively(homeDir)
    withContext(Dispatchers.IO) { Files.createDirectories(homeDir) }
    val socketPath = homeDir.resolve("unix.sock")
    val processBuilder = ProcessBuilder(
      "java",
      "-jar",
      jarPath.toString(),
      "--work-dir", homeDir.toString(),
      "--socket", socketPath.toString()
    )

    val process = withContext(Dispatchers.IO) { processBuilder.start() }
    log.info("Started worker process $workerId (PID: ${process.pid()})")
    val maxWaitTime = Duration.ofSeconds(10)
    val startTime = Instant.now()
    while (!Files.exists(socketPath)) {
      if (Instant.now().minus(maxWaitTime) > startTime) {
        process.destroyForcibly()
        throw RuntimeException("Worker $workerId failed to create socket file within timeout")
      }
      delay(100)
    }

    val channel = makeChannel(socketPath)
    val stub = SandboxEngineGrpcKt.SandboxEngineCoroutineStub(channel)
    log.info("Worker $workerId is ready")
    return RunningWorker(
      workerId = workerId,
      channel = channel,
      stub = stub,
      socketPath = socketPath,
      process = process
    )
  }
}
