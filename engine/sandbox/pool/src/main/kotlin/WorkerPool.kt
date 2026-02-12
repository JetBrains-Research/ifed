import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.consumeEach
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.time.delay
import org.jetbrains.ifed.sandbox.ExecuteRequest
import org.jetbrains.ifed.sandbox.ExecuteResponse
import org.slf4j.LoggerFactory
import java.time.Duration
import java.util.concurrent.atomic.AtomicBoolean

data class SandboxWorkerPoolConfig(
  val poolSize: Int,
  val idleTimeout: Duration,
)

class WorkerPool(
  private val config: SandboxWorkerPoolConfig,
  private val runtimes: WorkerRuntimeFactory,
  private val scope: CoroutineScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
) : AutoCloseable {

  private val log = LoggerFactory.getLogger(WorkerPool::class.java)
  private val stopped = Channel<StoppedWorker>(config.poolSize)
  private val running = Channel<RunningWorker>(config.poolSize)
  private var stopperJob: Job? = null
  private val started = AtomicBoolean(false)

  suspend fun start() {
    if (!started.compareAndSet(false, true)) {
      log.warn("Pool already started")
      return
    }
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
    check(started.get()) { "Pool not started" }
    var retries = 0
    while (currentCoroutineContext().isActive) {
      val worker = running.tryReceive().getOrNull() ?: select {
        running.onReceive { it }
        stopped.onReceive {
          try {
            it.run()
          } catch (e: Exception) {
            stopped.send(StoppedWorker(runtimes.create()))
            throw e
          }
        }
      }

      if (!worker.alive()) {
        log.warn("Worker ${worker.workerId} is not alive, restarting")
        stopped.send(worker.stop())
        if (++retries > config.poolSize) {
          throw IllegalStateException("All workers are dead, giving up after $retries retries")
        }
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

  override fun close() = runBlocking {
    log.info("Shutting down worker pool")
    stopperJob?.cancelAndJoin()
    log.info("Shutting down running workers")
    running.close()
    running.consumeEach {
      it.stop()
    }

    stopped.close()
    stopped.consumeEach {
      it.stop()
    }

    scope.cancel()
    log.info("Worker pool shut down")
  }
}
