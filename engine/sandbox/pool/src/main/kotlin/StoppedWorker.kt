package org.jetbrains.ifed.engine.sandbox.pool

import io.grpc.netty.NettyChannelBuilder
import io.netty.channel.unix.DomainSocketAddress
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.ifed.engine.api.server.LaunchConfig
import org.jetbrains.ifed.engine.sandbox.api.WorkerRuntime
import org.jetbrains.ifed.engine.sandbox.common.WorkerTransport
import org.jetbrains.ifed.sandbox.SandboxEngineGrpcKt

class StoppedWorker(private val runtime: WorkerRuntime) : AutoCloseable {
  val workerId: String = runtime.workerId
  suspend fun run(transport: WorkerTransport, launch: LaunchConfig? = null): RunningWorker = withContext(Dispatchers.IO) {
    val socketPath = runtime.start(launch)
    val channel = NettyChannelBuilder.forAddress(DomainSocketAddress(socketPath.toFile()))
      .eventLoopGroup(transport.eventLoopGroup)
      .channelType(transport.clientChannelType)
      .usePlaintext()
      .build()

    val stub = SandboxEngineGrpcKt.SandboxEngineCoroutineStub(channel)
    return@withContext RunningWorker(
      channel = channel,
      stub = stub,
      runtime = runtime,
    )
  }

  suspend fun stop() = runtime.stop()
  override fun close() = runtime.close()
}
