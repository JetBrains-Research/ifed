import com.google.common.io.MoreFiles.deleteRecursively
import com.google.common.io.RecursiveDeleteOption
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.Duration
import java.time.Instant
import java.util.*
import java.util.concurrent.TimeUnit

data class SubProcessWorkerRuntimeConfig(
  val baseDir: Path,
  val tffBatchSize: Int = 1,
)

class SubProcessWorkerRuntimeFactory(
  private val config: SubProcessWorkerRuntimeConfig,
  private val dirs: WorkerPaths
) : WorkerRuntimeFactory {
  private val jarPath: Path by lazy {
    val tempFile = Files.createTempFile("ifed-worker-", ".jar")
    tempFile.toFile().deleteOnExit()
    SubProcessWorkerRuntimeFactory::class.java.getResourceAsStream("/embedded/worker.jar")
      ?.use { Files.copy(it, tempFile, StandardCopyOption.REPLACE_EXISTING) }
      ?: error("Embedded worker JAR not found on classpath")
    tempFile
  }

  override fun create() = SubProcessWorkerRuntime(config, dirs, jarPath)
}

class SubProcessWorkerRuntime(
  private val config: SubProcessWorkerRuntimeConfig,
  dirs: WorkerPaths,
  private val jarPath: Path,
) : WorkerRuntime {
  companion object {
    private val log = LoggerFactory.getLogger(SubProcessWorkerRuntime::class.java)
  }

  override val workerId: String = UUID.randomUUID().toString()
  private val workDir = dirs.workDir(workerId)
  private var process: Process? = null
  private val socketPath = dirs.socketPath(workerId)

  override suspend fun start(): Path = withContext(Dispatchers.IO) {
    if (process != null) return@withContext socketPath
    if (Files.exists(workDir)) {
      deleteRecursively(workDir, RecursiveDeleteOption.ALLOW_INSECURE)
    }
    Files.createDirectories(workDir)
    val stdoutLog = workDir.resolve("stdout.log")
    val stderrLog = workDir.resolve("stderr.log")
    val running = ProcessBuilder(
      "java",
      "-jar",
      jarPath.toString(),
      "--tff-batch-size", config.tffBatchSize.toString(),
      "--socket", socketPath.toString(),
      "--id", workerId
    )
      .redirectOutput(stdoutLog.toFile())
      .redirectError(stderrLog.toFile())
      .start()

    log.info("Started worker process $workerId (PID: ${running.pid()}, logs in: $workDir)")
    val maxWaitTime = Duration.ofSeconds(10)
    val startTime = Instant.now()
    while (!Files.exists(socketPath)) {
      if (Instant.now().minus(maxWaitTime) > startTime) {
        running.destroyForcibly()
        val stdout = if (Files.exists(stdoutLog)) Files.readString(stdoutLog) else "N/A"
        val stderr = if (Files.exists(stderrLog)) Files.readString(stderrLog) else "N/A"
        throw RuntimeException("Worker $workerId failed to create socket file within timeout.\nStdout: $stdout\nStderr: $stderr")
      }
      delay(100)
    }

    process = running
    log.info("Worker $workerId is ready")
    return@withContext socketPath
  }

  override suspend fun stop() = withContext(Dispatchers.IO) {
    val running = process
    process = null
    if (running == null) return@withContext

    log.info("Stopping worker $workerId")
    try {
      running.destroy()
      val waitResult = running.waitFor(5, TimeUnit.SECONDS)
      if (!waitResult) {
        running.destroyForcibly()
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
  }

  override suspend fun wait(): Unit = withContext(Dispatchers.IO) {
    process?.waitFor() ?: throw IllegalStateException("Worker $workerId not started")
  }

  override fun alive() = process?.isAlive == true
}
