package org.jetbrains.ifed.engine.sandbox.pool

import io.grpc.netty.NettyChannelBuilder
import io.netty.channel.unix.DomainSocketAddress
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.ifed.engine.sandbox.api.WorkerRuntime
import org.jetbrains.ifed.engine.sandbox.transport.WorkerTransport
import org.jetbrains.ifed.sandbox.SandboxEngineGrpcKt

class StoppedWorker(private val runtime: WorkerRuntime) : AutoCloseable {
  suspend fun run(): RunningWorker = withContext(Dispatchers.IO) {
    val transport = WorkerTransport()
    try {
      val socketPath = runtime.start()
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
        transport = transport
      )
    } catch (e: Exception) {
      transport.close()
      throw e
    }
  }

  suspend fun stop() = runtime.stop()
  override fun close() = runtime.close()
}
