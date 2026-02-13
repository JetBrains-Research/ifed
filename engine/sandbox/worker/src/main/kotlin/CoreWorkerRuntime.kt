import io.grpc.ForwardingServerCall.SimpleForwardingServerCall
import io.grpc.Metadata
import io.grpc.Server
import io.grpc.ServerCall
import io.grpc.ServerCallHandler
import io.grpc.ServerInterceptor
import io.grpc.Status
import io.grpc.StatusRuntimeException
import io.grpc.netty.NettyServerBuilder
import org.jetbrains.ifed.sandbox.ExecuteRequest
import org.jetbrains.ifed.sandbox.ExecuteResponse
import io.netty.channel.unix.DomainSocketAddress
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.ifed.engine.sandbox.transport.WorkerTransport
import org.jetbrains.ifed.sandbox.SandboxEngineGrpcKt
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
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

  override suspend fun start(): Path = withContext(Dispatchers.IO) {
    if (server != null) return@withContext socketPath
    val newTransport = WorkerTransport()
    try {
      Files.deleteIfExists(socketPath)
      server = NettyServerBuilder.forAddress(DomainSocketAddress(socketPath.toFile()))
        .channelType(newTransport.serverChannelType)
        .bossEventLoopGroup(newTransport.eventLoopGroup)
        .workerEventLoopGroup(newTransport.eventLoopGroup)
        .addService(service)
        .intercept(ExceptionTransmittingInterceptor)
        .build()
        .start()
      log.info("Worker $workerId: started on Unix socket: $socketPath")
      transport = newTransport
      socketPath
    } catch (e: Exception) {
      log.error("Worker $workerId: failed to start: ${e.message}", e)
      newTransport.close()
      Files.deleteIfExists(socketPath)
      throw e
    }
  }

  override suspend fun stop(): Unit = withContext(Dispatchers.IO) {
    val running = server
    if (running != null) {
      log.info("Worker $workerId: shutting down")
      try {
        running.shutdown()
        if (!running.awaitTermination(5, TimeUnit.SECONDS)) {
          log.warn("Worker $workerId: server did not terminate in time, forcing shutdown")
          running.shutdownNow()
        }
      } catch (e: Exception) {
        log.warn("Worker $workerId: error shutting down server: ${e.message}")
        running.shutdownNow()
      }

      server = null
    }

    transport?.close()
    try {
      Files.deleteIfExists(socketPath)
    } catch (e: Exception) {
      log.warn("Worker $workerId: error deleting socket file: ${e.message}")
    }

    log.info("Worker $workerId: stopped")
  }

  override suspend fun wait() = withContext(Dispatchers.IO) {
    server?.awaitTermination() ?: throw IllegalStateException("Worker not started")
  }

  override fun alive() = server?.isShutdown == false
}
