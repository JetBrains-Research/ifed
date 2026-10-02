package org.jetbrains.ifed.engine.sandbox.worker

import io.grpc.*
import io.grpc.ForwardingServerCall.SimpleForwardingServerCall
import io.grpc.netty.NettyServerBuilder
import io.netty.channel.unix.DomainSocketAddress
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.ifed.engine.api.server.LaunchConfig
import org.jetbrains.ifed.engine.sandbox.api.WorkerCleanupException
import org.jetbrains.ifed.engine.sandbox.api.WorkerRuntime
import org.jetbrains.ifed.engine.sandbox.common.WorkerTransport
import org.jetbrains.ifed.sandbox.SandboxEngineGrpcKt
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.TimeUnit

private object ExceptionTransmittingInterceptor : ServerInterceptor {
  override fun <ReqT, RespT> interceptCall(
    call: ServerCall<ReqT, RespT>,
    headers: Metadata,
    next: ServerCallHandler<ReqT, RespT>
  ): ServerCall.Listener<ReqT> {
    val wrappedCall = object : SimpleForwardingServerCall<ReqT, RespT>(call) {
      override fun close(status: Status, trailers: Metadata) {
        if (status.code == Status.Code.UNKNOWN && status.description == null && status.cause != null) {
          val newStatus = Status.INTERNAL.withDescription(status.cause!!.stackTraceToString()).withCause(status.cause)
          super.close(newStatus, trailers)
        } else {
          super.close(status, trailers)
        }
      }
    }
    return next.startCall(wrappedCall, headers)
  }
}

class CoreWorkerRuntime(
  private val socketPath: Path,
  override val workerId: String,
  private val service: SandboxEngineGrpcKt.SandboxEngineCoroutineImplBase
) : WorkerRuntime {
  companion object {
    private val log = LoggerFactory.getLogger(CoreWorkerRuntime::class.java)
  }

  private var transport: WorkerTransport? = null
  private var server: Server? = null

  override suspend fun start(launch: LaunchConfig): Path = withContext(Dispatchers.IO) {
    if (server != null) return@withContext socketPath
    val newTransport = WorkerTransport().also { transport = it }
    try {
      Files.deleteIfExists(socketPath)
      server = NettyServerBuilder.forAddress(DomainSocketAddress(socketPath.toFile()))
        .channelType(newTransport.serverChannelType)
        .bossEventLoopGroup(newTransport.eventLoopGroup)
        .workerEventLoopGroup(newTransport.eventLoopGroup)
        .addService(service)
        .intercept(ExceptionTransmittingInterceptor)
        .build()
      checkNotNull(server).start()
      Files.setPosixFilePermissions(socketPath, PosixFilePermissions.fromString("rw-------"))
      log.info("Started on Unix socket: $socketPath")
      transport = newTransport
      socketPath
    } catch (e: Exception) {
      log.error("Failed to start: ${e.message}", e)
      try { stop() } catch (cleanup: Throwable) { if (cleanup !== e) e.addSuppressed(cleanup) }
      throw e
    }
  }

  override suspend fun stop(): Unit = withContext(NonCancellable + Dispatchers.IO) {
    val running = server
    if (running != null) {
      log.info("Shutting down grpc server")
      try {
        running.shutdown()
        if (!running.awaitTermination(5, TimeUnit.SECONDS)) {
          log.warn("Server did not terminate in time, forcing shutdown")
          running.shutdownNow()
        }
      } catch (e: Exception) {
        log.warn("Error shutting down server: ${e.message}")
        running.shutdownNow()
      }

      check(running.awaitTermination(2, TimeUnit.SECONDS)) { "Worker service termination could not be confirmed" }
      log.info("Grpc server stopped")
      server = null
    }

    log.info("Stopping transport")
    try {
      transport?.close()
      transport = null
      Files.deleteIfExists(socketPath)
    } catch (e: Throwable) {
      throw WorkerCleanupException(e)
    }

    log.info("Runtime stopped")
  }

  override suspend fun wait() = withContext(Dispatchers.IO) {
    server?.awaitTermination() ?: throw IllegalStateException("Worker not started")
  }

  override fun alive() = server?.isShutdown == false
}
