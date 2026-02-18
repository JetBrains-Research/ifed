package org.jetbrains.ifed.engine.sandbox.pool

import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.consumeEach
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.time.delay
import org.jetbrains.ifed.engine.sandbox.api.WorkerRuntimeFactory
import org.jetbrains.ifed.engine.sandbox.common.WorkerPaths
import org.jetbrains.ifed.sandbox.ExecuteRequest
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteRecursively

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
    val log: Logger = LoggerFactory.getLogger(WorkerPool::class.java)
  }

  private val stopped = Channel<StoppedWorker>(config.workerCount)
  private val running = Channel<RunningWorker>(config.workerCount)
  private var stopperJob: Job? = null
  private val started = AtomicBoolean(false)

  suspend fun start() {
    if (!started.compareAndSet(false, true)) {
      log.warn("Pool already started")
      return
    }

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
  suspend fun post(command: WorkerCommand) {
    check(started.get()) { "Pool not started" }
    var retries = 0
    while (currentCoroutineContext().isActive) {
      log.debug("Selecting worker for command")
      val worker = running.tryReceive().getOrNull() ?: select {
        running.onReceive { it }
        stopped.onReceive {
          try {
            log.debug("Starting new worker")
            it.run()
          } catch (e: Exception) {
            log.warn("Failed to start worker: ${e.message}", e)
            stopped.send(StoppedWorker(runtimes.create()))
            throw e
          }
        }
      }

      log.debug("Worker ${worker.workerId} selected for command")
      if (!worker.alive()) {
        log.warn("Worker ${worker.workerId} is not alive, restarting")
        stopped.send(worker.stop())
        if (++retries > config.workerCount) {
          throw IllegalStateException("All workers are dead, giving up after $retries retries")
        }
        continue
      }

      val workerPaths = WorkerPaths(worker.workerId)
      val inputDir = workerPaths.inputDir.also { ensureEmptyDir(it) }
      val outputDir = workerPaths.outputDir.also { ensureEmptyDir(it) }
      val request = try {
        command.makeRequest(inputDir, outputDir)
      } catch (e: Exception) {
        log.warn("Command for worker ${worker.workerId} failed to make request", e)
        running.send(worker)
        throw e
      }

      try {
        val response = try {
          worker.execute(request, config.executionTimeout)
        } catch (e: io.grpc.StatusException) {
          if (e.status.code == io.grpc.Status.Code.DEADLINE_EXCEEDED) {
            log.error("Worker ${worker.workerId} timed out after ${config.executionTimeout}")
            stopped.send(worker.stop())
            throw RuntimeException("Worker execution timed out after ${config.executionTimeout}", e)
          }
          log.warn("Worker ${worker.workerId} failed to execute", e)
          stopped.send(worker.stop())
          throw e
        } catch (e: Exception) {
          log.warn("Worker ${worker.workerId} failed to execute", e)
          stopped.send(worker.stop())
          throw e
        }

        log.debug("Worker ${worker.workerId} executed command and goes back to pool")
        running.send(worker)
        if (response.error.isNotEmpty()) {
          throw RuntimeException("Worker execution failed: ${response.error}")
        }

        return command.done()
      } finally {
        clearDirectory(inputDir)
        clearDirectory(outputDir)
      }
    }

    throw IllegalStateException("Pool is closed")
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

  @OptIn(ExperimentalPathApi::class)
  private fun clearDirectory(dir: Path) {
    if (!Files.exists(dir)) return
    Files.newDirectoryStream(dir).use { stream ->
      stream.forEach { it.deleteRecursively() }
    }
  }

  private fun ensureEmptyDir(dir: Path) {
    if (Files.exists(dir)) {
      clearDirectory(dir)
    } else {
      dir.createDirectories()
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
