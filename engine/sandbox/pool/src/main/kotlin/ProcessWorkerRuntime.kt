import com.google.common.io.MoreFiles.deleteRecursively
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.util.*
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class ProcessWorkerRuntimeFactory(
  private val baseDir: Path,
  private val jarPath: Path
) : WorkerRuntimeFactory {
  override fun create() = ProcessWorkerRuntime(baseDir, jarPath)
}

class ProcessWorkerRuntime(
  baseDir: Path,
  private val jarPath: Path,
  override val workerId: String = UUID.randomUUID().toString(),
) : WorkerRuntime {
  companion object {
    private val log = LoggerFactory.getLogger(ProcessWorkerRuntime::class.java)
  }

  private val workDir = baseDir.resolve("worker-$workerId")
  private var process: Process? = null
  private val socketPath = workDir.resolve("unix.sock")
  private val stopping = AtomicBoolean(false)

  override suspend fun start(): Path = withContext(Dispatchers.IO) {
    deleteRecursively(workDir)
    Files.createDirectories(workDir)
    val processBuilder = ProcessBuilder(
      "java",
      "-jar",
      jarPath.toString(),
      "--work-dir", workDir.toString(),
      "--socket", socketPath.toString()
    )

    val startedProcess = processBuilder.start()
    process = startedProcess
    log.info("Started worker process $workerId (PID: ${startedProcess.pid()})")
    val maxWaitTime = Duration.ofSeconds(10)
    val startTime = Instant.now()
    while (!Files.exists(socketPath)) {
      if (Instant.now().minus(maxWaitTime) > startTime) {
        startedProcess.destroyForcibly()
        throw RuntimeException("Worker $workerId failed to create socket file within timeout")
      }
      delay(100)
    }

    log.info("Worker $workerId is ready")
    return@withContext socketPath
  }

  override suspend fun stop() = withContext(Dispatchers.IO) {
    if (!stopping.compareAndSet(false, true)) return@withContext
    log.info("Stopping worker $workerId")

    val currentProcess = process
    if (currentProcess != null) {
      try {
        currentProcess.destroy()
        val waitResult = currentProcess.waitFor(5, TimeUnit.SECONDS)
        if (!waitResult) {
          currentProcess.destroyForcibly()
        }
      } catch (e: Exception) {
        log.warn("Error stopping process for worker $workerId: ${e.message}")
      }
    }

    try {
      Files.deleteIfExists(socketPath)
    } catch (e: Exception) {
      log.warn("Error deleting socket file for worker $workerId: ${e.message}")
    }

    log.info("Worker $workerId stopped")
  }

  override suspend fun wait(): Unit = withContext(Dispatchers.IO) {
    process?.waitFor() ?: throw IllegalStateException("Worker $workerId not started")
  }

  override fun alive() = process?.isAlive == true
}
