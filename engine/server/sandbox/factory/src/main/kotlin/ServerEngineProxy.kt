package org.jetbrains.ifed.engine.server.sandbox.factory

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
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.protobuf.ProtoBuf
import kotlinx.serialization.serializer
import org.jetbrains.ifed.engine.api.ExecutionEngineType
import org.jetbrains.ifed.engine.server.api.*
import org.jetbrains.ifed.sandbox.CommandType
import org.jetbrains.ifed.sandbox.ExecuteRequest
import org.jetbrains.ifed.sandbox.ExecuteResponse
import org.jetbrains.ifed.sandbox.SandboxEngineGrpc
import java.io.Closeable
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import com.google.protobuf.ByteString as ProtoByteString

/**
 * Returns the appropriate EventLoopGroup and Channel class for Unix domain sockets
 * based on the current operating system.
 * - macOS: Uses KQueue
 * - Linux: Uses Epoll
 */
private fun createDomainSocketTransport(): Pair<EventLoopGroup, Class<out Channel>> {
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

/**
 * Creates a gRPC channel connected to a Unix domain socket.
 */
fun createUnixDomainSocketChannel(socketPath: Path): ManagedChannel {
  val (eventLoopGroup, channelType) = createDomainSocketTransport()
  return NettyChannelBuilder.forAddress(DomainSocketAddress(socketPath.toFile()))
    .eventLoopGroup(eventLoopGroup)
    .channelType(channelType)
    .usePlaintext()
    .build()
}

class ServerEngineProxy(
  private val engineType: ExecutionEngineType,
  private val channel: ManagedChannel
) : ServerEngine, Closeable {

  private val stub = SandboxEngineGrpc.newBlockingStub(channel)

  @OptIn(ExperimentalSerializationApi::class)
  private inline fun <reified T> buildRequest(commandType: CommandType, payload: T): ExecuteRequest {
    val serializer = serializer<T>()
    val bytes = ProtoBuf.encodeToByteArray(serializer, payload)
    return ExecuteRequest.newBuilder()
      .setEngineType(engineType.name)
      .setCommandType(commandType)
      .setPayload(ProtoByteString.copyFrom(bytes))
      .build()
  }

  private fun checkResponse(response: ExecuteResponse) {
    if (response.error.isNotEmpty()) {
      throw RuntimeException("Sandbox execution failed: ${response.error}")
    }
  }

  private suspend fun execute(request: ExecuteRequest): ExecuteResponse = withContext(Dispatchers.IO) {
    stub.execute(request)
  }

  override suspend fun init(ctx: InitEngineContext) {
    val request = buildRequest(CommandType.CT_INIT, ctx)
    val response = execute(request)
    checkResponse(response)
  }

  override suspend fun prepare(ctx: PrepareEngineContext) {
    val request = buildRequest(CommandType.CT_PREPARE, ctx)
    val response = execute(request)
    checkResponse(response)
  }

  override suspend fun aggregate(ctx: AggregateEngineContext) {
    val request = buildRequest(CommandType.CT_AGGREGATE, ctx)
    val response = execute(request)
    checkResponse(response)
  }

  override suspend fun finalize(ctx: FinalizeEngineContext) {
    val request = buildRequest(CommandType.CT_FINALIZE, ctx)
    val response = execute(request)
    checkResponse(response)
  }

  override suspend fun createAgentPlan(ctx: CreateAgentPlanContext) {
    val request = buildRequest(CommandType.CT_AGENT_PLAN, ctx)
    val response = execute(request)
    checkResponse(response)
  }

  override fun close() {
    channel.shutdown().awaitTermination(5, TimeUnit.SECONDS)
  }
}
