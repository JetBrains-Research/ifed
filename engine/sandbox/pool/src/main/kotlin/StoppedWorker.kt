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
import kotlinx.coroutines.withContext
import org.jetbrains.ifed.sandbox.SandboxEngineGrpcKt
import java.nio.file.Path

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

class StoppedWorker(private val runtime: WorkerRuntime) {
  suspend fun run(): RunningWorker = withContext(Dispatchers.IO) {
    val socketPath = runtime.start()
    val channel = makeChannel(socketPath)
    val stub = SandboxEngineGrpcKt.SandboxEngineCoroutineStub(channel)
    return@withContext RunningWorker(
      channel = channel,
      stub = stub,
      runtime = runtime
    )
  }
}
