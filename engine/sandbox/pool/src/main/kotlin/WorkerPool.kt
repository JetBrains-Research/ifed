package org.jetbrains.ifed.engine.sandbox.pool

import io.grpc.Status
import io.grpc.StatusException
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.consumeEach
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.time.delay
import org.jetbrains.ifed.engine.sandbox.api.WorkerRuntimeFactory
import org.jetbrains.ifed.engine.sandbox.common.WorkerPaths
import org.jetbrains.ifed.engine.sandbox.common.WorkerTransport
import org.jetbrains.ifed.sandbox.ExecuteRequest
import org.jetbrains.ifed.sandbox.ExecuteResponse
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.io.path.ExperimentalPathApi

data class WorkerPoolConfig(
  val workerCount: Int,
  val idleTimeout: Duration,
  val executionTimeout: Duration = Duration.ofMinutes(10),
)

interface WorkerCommand {
  fun makeRequest(inputDir: Path, outputDir: Path): ExecuteRequest
  fun done()
}

class WorkerPool(
  private val config: WorkerPoolConfig,
  private val runtimes: WorkerRuntimeFactory,
  private val scope: CoroutineScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
) : AutoCloseable {
  companion object {
    private val log: Logger = LoggerFactory.getLogger(WorkerPool::class.java)
  }

  private val stopped = Channel<StoppedWorker>(config.workerCount)
  private val running = Channel<RunningWorker>(config.workerCount)
  private var stopperJob: Job? = null
  private val started = AtomicBoolean(false)
  private lateinit var transport: WorkerTransport

  suspend fun start() {
    if (!started.compareAndSet(false, true)) {
      log.warn("Pool already started")
      return
    }

    transport = WorkerTransport()
    repeat(config.workerCount) {
      stopped.send(StoppedWorker(runtimes.create()))
    }

    log.info("Initialized worker pool with ${config.workerCount} cold workers")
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

  @OptIn(ExperimentalPathApi::class)
  suspend fun post(command: WorkerCommand): ByteArray {
    check(started.get()) { "Pool not started" }
    var retries = 0
    while (currentCoroutineContext().isActive) {
      val worker = selectWorker()
      if (!ensureAlive(worker, retries)) {
        ++retries
        continue
      }

      val paths = WorkerPaths(worker.workerId).apply { cleanup() }
      // Tracks whether `execute()` stopped the worker (e.g., on timeout/cancel).
      // If false, the worker is still alive and must be returned to the pool —
      // but only AFTER paths.cleanup() runs, otherwise a concurrent post() can
      // populate inputDir while a still-pending cleanup wipes its files.
      var workerStopped = false
      try {
        val payload = execute(worker, command, paths) { workerStopped = true }
        paths.cleanup()
        running.send(worker)
        return payload
      } catch (e: Throwable) {
        paths.cleanup()
        if (!workerStopped) running.send(worker)
        throw e
      }
    }

    throw IllegalStateException("Pool is closed")
  }

  private suspend fun selectWorker() = running.tryReceive().getOrNull() ?: select {
    log.debug("Selecting worker for command")
    running.onReceive { it }
    stopped.onReceive {
      try {
        log.debug("Starting new worker")
        it.run(transport)
      } catch (e: Exception) {
        log.warn("Failed to start worker: ${e.message}", e)
        stopped.send(StoppedWorker(runtimes.create()))
        throw e
      }
    }
  }.also { log.debug("Selected worker ${it.workerId}") }

  private suspend fun ensureAlive(worker: RunningWorker, attempt: Int) = if (!worker.alive()) {
    log.warn("Worker ${worker.workerId} is not alive, restarting")
    stopped.send(worker.stop())
    if (attempt > config.workerCount) {
      throw IllegalStateException("All workers are dead, giving up after $attempt retries")
    }
    false
  } else {
    true
  }

  private suspend fun execute(
    worker: RunningWorker,
    command: WorkerCommand,
    paths: WorkerPaths,
    onWorkerStopped: () -> Unit,
  ): ByteArray {
    val request = try {
      command.makeRequest(paths.inputDir, paths.outputDir)
    } catch (e: Exception) {
      log.warn("Command for worker ${worker.workerId} failed to make request", e)
      throw e
    }
    val response = try {
      worker.execute(request, config.executionTimeout)
    } catch (e: CancellationException) {
      withContext(NonCancellable) {
        log.info("Worker ${worker.workerId} execution cancelled, stopping process")
        stopped.send(worker.stop())
        onWorkerStopped()
      }
      throw e
    } catch (e: StatusException) {
      stopped.send(worker.stop())
      onWorkerStopped()
      if (e.status.code == Status.Code.DEADLINE_EXCEEDED) {
        log.warn("Worker ${worker.workerId} timed out after ${config.executionTimeout}")
        throw RuntimeException("Worker execution timed out after ${config.executionTimeout}", e)
      }
      log.warn("Worker ${worker.workerId} failed to execute", e)
      throw e
    } catch (e: Exception) {
      log.warn("Worker ${worker.workerId} failed to execute", e)
      stopped.send(worker.stop())
      onWorkerStopped()
      throw e
    }

    val payload = checkResponse(response)
    command.done()
    log.debug("Worker ${worker.workerId} executed command")
    return payload
  }

  private fun checkResponse(response: ExecuteResponse): ByteArray {
    if (response.error.isNotEmpty()) {
      throw RuntimeException("Worker execution failed: ${response.error}")
    }
    return response.payload.toByteArray()
  }

  private suspend fun stopIdle() {
    var worker = running.tryReceive().getOrNull()
    while (worker != null && worker.idlePeriod() > config.idleTimeout) {
      log.debug("Stopping idle worker ${worker.workerId}")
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

    if (started.get()) {
      transport.close()
    }

    scope.cancel()
    log.info("Worker pool shut down")
  }
}
