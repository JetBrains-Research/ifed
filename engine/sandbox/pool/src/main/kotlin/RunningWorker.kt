import io.grpc.ManagedChannel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.ifed.sandbox.ExecuteRequest
import org.jetbrains.ifed.sandbox.ExecuteResponse
import org.jetbrains.ifed.sandbox.SandboxEngineGrpc
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.util.concurrent.TimeUnit

class RunningWorker(
  val workerId: String,
  private val channel: ManagedChannel,
  private val stub: SandboxEngineGrpc.SandboxEngineBlockingStub,
  private val socketPath: Path,
  private val process: Process,
) {
  companion object {
    private val log = LoggerFactory.getLogger(RunningWorker::class.java)
  }

  private var lastAccessTime: Instant = Instant.now()

  fun alive() = process.isAlive
  fun execute(request: ExecuteRequest): ExecuteResponse {
    return stub.execute(request).also {
      lastAccessTime = Instant.now()
    }
  }

  suspend fun idlePeriod(): Duration = withContext(Dispatchers.IO) {
    Duration.between(lastAccessTime, Instant.now())
  }

  suspend fun stop(): StoppedWorker = withContext(Dispatchers.IO) {
    log.info("Stopping worker $workerId")
    try {
      channel.shutdown()
      channel.awaitTermination(5, TimeUnit.SECONDS)
    } catch (e: Exception) {
      log.warn("Error shutting down channel for worker $workerId: ${e.message}")
    }

    try {
      process.destroy()
      val waitResult = process.waitFor(5, TimeUnit.SECONDS)
      if (!waitResult) {
        process.destroyForcibly()
      }
    } catch (e: Exception) {
      log.warn("Error stopping process for worker $workerId: ${e.message}")
    }

    try {
      Files.deleteIfExists(socketPath)
    } catch (e: Exception) {
      log.warn("Error deleting socket file for worker $workerId: ${e.message}")
    }

    log.info("Worker $workerId stopped")
    return@withContext StoppedWorker(workerId)
  }
}
