import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.consumeEach
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.time.delay
import org.jetbrains.ifed.sandbox.ExecuteRequest
import org.jetbrains.ifed.sandbox.ExecuteResponse
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration

data class SandboxWorkerPoolConfig(
  val poolSize: Int,
  val workerJarPath: Path,
  val workDir: Path,
  val idleTimeout: Duration,
)

class SandboxWorkerPool(
  private val config: SandboxWorkerPoolConfig,
  private val scope: CoroutineScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
) : AutoCloseable {

  private val log = LoggerFactory.getLogger(SandboxWorkerPool::class.java)
  private val stoppedWorkers = Channel<StoppedWorker>(config.poolSize)
  private val runningWorkers = Channel<RunningWorker>(config.poolSize)
  private var stopperJob: Job? = null

  suspend fun start() {
    config.workDir.let {
      Files.deleteIfExists(it)
      Files.createDirectories(it)
    }

    repeat(config.poolSize) { stoppedWorkers.send(StoppedWorker()) }
    log.info("Initialized worker pool with ${config.poolSize} cold workers")

    stopperJob = scope.launch {
      while (currentCoroutineContext().isActive) {
        delay(config.idleTimeout)
        try {
          stopIdleWorkers()
        } catch (e: Exception) {
          log.error("Error in stopper routine", e)
        }
      }
    }
  }

  suspend fun post(request: ExecuteRequest): ExecuteResponse {
    while (currentCoroutineContext().isActive) {
      val worker = runningWorkers.tryReceive().getOrNull() ?: select {
        runningWorkers.onReceive { it }
        stoppedWorkers.onReceive {
          try {
            it.run(config.workDir, config.workerJarPath)
          } catch (e: Exception) {
            stoppedWorkers.send(it)
            log.error("Error starting worker ${it.workerId}", e)
            throw e
          }
        }
      }

      if (!worker.alive()) {
        log.warn("Worker ${worker.workerId} is not alive, restarting")
        stoppedWorkers.send(worker.stop())
        continue
      }

      try {
        return worker.execute(request)
      } finally {
        runningWorkers.send(worker)
      }
    }

    throw IllegalStateException("Pool is closed")
  }

  private suspend fun stopIdleWorkers() {
    val idleTimeout = config.idleTimeout
    var worker = runningWorkers.tryReceive().getOrNull()
    while (worker != null && worker.idlePeriod() > idleTimeout) {
      stoppedWorkers.send(worker.stop())
      worker = runningWorkers.tryReceive().getOrNull()
    }
  }

  override fun close() = runBlocking {
    log.info("Shutting down worker pool")
    stopperJob?.cancelAndJoin()
    stoppedWorkers.close()
    log.info("Shutting down running workers")
    runningWorkers.consumeEach { it.stop() }
    runningWorkers.close()
    scope.cancel()
    log.info("Worker pool shut down")
  }
}
