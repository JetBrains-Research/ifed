import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.consumeEach
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.time.delay
import org.jetbrains.ifed.sandbox.ExecuteRequest
import org.jetbrains.ifed.sandbox.ExecuteResponse
import org.slf4j.LoggerFactory
import java.time.Duration

data class SandboxWorkerPoolConfig(
  val poolSize: Int,
  val idleTimeout: Duration,
)

class SandboxWorkerPool(
  private val config: SandboxWorkerPoolConfig,
  private val runtimes: WorkerRuntimeFactory,
  private val scope: CoroutineScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
) : AutoCloseable {

  private val log = LoggerFactory.getLogger(SandboxWorkerPool::class.java)
  private val stopped = Channel<StoppedWorker>(config.poolSize)
  private val running = Channel<RunningWorker>(config.poolSize)
  private var stopperJob: Job? = null
  @Volatile
  private var started = false

  suspend fun start() {
    if (started) {
      log.warn("Pool already started")
      return
    }
    started = true
    repeat(config.poolSize) {
      stopped.send(StoppedWorker(runtimes.create()))
    }

    log.info("Initialized worker pool with ${config.poolSize} cold workers")
    stopperJob = scope.launch {
      while (currentCoroutineContext().isActive) {
        delay(config.idleTimeout)
        try {
          stopIdle()
        } catch (e: Exception) {
          log.error("Error in stopper routine", e)
        }
      }
    }
  }

  suspend fun post(request: ExecuteRequest): ExecuteResponse {
    check(started) { "Pool not started" }
    while (currentCoroutineContext().isActive) {
      val worker = running.tryReceive().getOrNull() ?: select {
        running.onReceive { it }
        stopped.onReceive {
          try {
            it.run()
          } catch (e: Exception) {
            stopped.send(it)
            throw e
          }
        }
      }

      if (!worker.alive()) {
        log.warn("Worker ${worker.workerId} is not alive, restarting")
        stopped.send(worker.stop())
        continue
      }

      try {
        val response = worker.execute(request)
        running.send(worker)
        return response
      } catch (e: Exception) {
        log.warn("Worker ${worker.workerId} failed to execute, restarting", e)
        stopped.send(worker.stop())
        throw e
      }
    }

    throw IllegalStateException("Pool is closed")
  }

  private suspend fun stopIdle() {
    var worker = running.tryReceive().getOrNull()
    while (worker != null && worker.idlePeriod() > config.idleTimeout) {
      stopped.send(worker.stop())
      worker = running.tryReceive().getOrNull()
    }
    if (worker != null) {
      running.send(worker)
    }
  }

  override fun close() = runBlocking(Dispatchers.IO) {
    log.info("Shutting down worker pool")
    scope.cancel()
    stopperJob?.join()
    log.info("Shutting down running workers")
    running.close()
    running.consumeEach { it.stop() }
    stopped.close()
    stopped.consumeEach { }
    log.info("Worker pool shut down")
  }
}
