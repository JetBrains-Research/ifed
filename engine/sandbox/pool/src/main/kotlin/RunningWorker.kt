import io.grpc.ManagedChannel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.ifed.engine.sandbox.transport.WorkerTransport
import org.jetbrains.ifed.sandbox.ExecuteRequest
import org.jetbrains.ifed.sandbox.ExecuteResponse
import org.jetbrains.ifed.sandbox.SandboxEngineGrpcKt
import org.slf4j.LoggerFactory
import java.time.Duration
import java.time.Instant
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class RunningWorker(
  private val channel: ManagedChannel,
  private val stub: SandboxEngineGrpcKt.SandboxEngineCoroutineStub,
  private val runtime: WorkerRuntime,
  private val transport: WorkerTransport,
) {
  companion object {
    private val log = LoggerFactory.getLogger(RunningWorker::class.java)
  }

  val workerId = runtime.workerId
  private val lastAccessTime = AtomicReference(Instant.now())

  fun alive() = runtime.alive()
  suspend fun execute(request: ExecuteRequest): ExecuteResponse {
    return stub.execute(request).also { lastAccessTime.set(Instant.now()) }
  }

  fun idlePeriod(): Duration = Duration.between(lastAccessTime.get(), Instant.now())

  suspend fun stop() = withContext(Dispatchers.IO) {
    try {
      channel.shutdown()
      channel.awaitTermination(5, TimeUnit.SECONDS)
    } catch (e: Exception) {
      log.warn("Worker ${runtime.workerId}: error shutting down channel: ${e.message}")
    }

    transport.close()
    runtime.stop()
    return@withContext StoppedWorker(runtime)
  }
}
