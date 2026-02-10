import com.google.common.io.MoreFiles.deleteRecursively
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.jetbrains.ifed.engine.server.sandbox.factory.createUnixDomainSocketChannel
import org.jetbrains.ifed.sandbox.SandboxEngineGrpc
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.util.*

class StoppedWorker(
  val workerId: String = UUID.randomUUID().toString()
) {
  companion object {
    private val log = LoggerFactory.getLogger(StoppedWorker::class.java)
  }

  suspend fun run(baseDir: Path, jarPath: Path): RunningWorker {
    val homeDir = baseDir.resolve("worker-$workerId")
    deleteRecursively(homeDir)
    withContext(Dispatchers.IO) { Files.createDirectories(homeDir) }
    val socketPath = homeDir.resolve("unix.sock")
    val processBuilder = ProcessBuilder(
      "java",
      "-jar",
      jarPath.toString(),
      "--work-dir", homeDir.toString(),
      "--socket", socketPath.toString()
    )

    val process = withContext(Dispatchers.IO) { processBuilder.start() }
    log.info("Started worker process $workerId (PID: ${process.pid()})")
    val maxWaitTime = Duration.ofSeconds(10)
    val startTime = Instant.now()
    while (!Files.exists(socketPath)) {
      if (Instant.now().minus(maxWaitTime) > startTime) {
        process.destroyForcibly()
        throw RuntimeException("Worker $workerId failed to create socket file within timeout")
      }
      delay(100)
    }

    val channel = createUnixDomainSocketChannel(socketPath)
    val stub = SandboxEngineGrpc.newBlockingStub(channel)
    log.info("Worker $workerId is ready")
    return RunningWorker(
      workerId = workerId,
      channel = channel,
      stub = stub,
      socketPath = socketPath,
      process = process
    )
  }
}
