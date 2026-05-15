package org.jetbrains.ifed.engine.sandbox.pool

import io.grpc.Status
import io.grpc.StatusException
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedReceiveChannelException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.time.delay
import org.jetbrains.ifed.engine.api.server.NoopTaskEnvironment
import org.jetbrains.ifed.engine.api.server.TaskEnvironment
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
  private val scope: CoroutineScope = CoroutineScope(Dispatchers.Default + SupervisorJob()),
) : AutoCloseable {
  companion object {
    private val log: Logger = LoggerFactory.getLogger(WorkerPool::class.java)
  }

  private val mutex = Mutex()
  private val idle = ArrayDeque<RunningWorker>()
  private val stopped = ArrayDeque<StoppedWorker>()
  private val busy = mutableSetOf<RunningWorker>()
  // Total runtimes owned by the pool (idle + busy + stopped + in-flight being started)
  private var totalWorkers = 0
  private val freedSlot = Channel<Unit>(Channel.UNLIMITED)
  private var stopperJob: Job? = null
  private val started = AtomicBoolean(false)
  private val closed = AtomicBoolean(false)
  private lateinit var transport: WorkerTransport

  suspend fun start() {
    if (!started.compareAndSet(false, true)) {
      log.warn("Pool already started")
      return
    }
    transport = WorkerTransport()
    log.info("Initialized worker pool (capacity=${config.workerCount}, on-demand)")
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
  suspend fun post(command: WorkerCommand, env: TaskEnvironment = NoopTaskEnvironment): ByteArray {
    if (closed.get()) throw ClosedReceiveChannelException("Pool is closed")
    check(started.get()) { "Pool not started" }
    var retries = 0
    while (currentCoroutineContext().isActive) {
      if (closed.get()) throw ClosedReceiveChannelException("Pool is closed")
      val worker = acquireWorker(env)
      if (!ensureAlive(worker, retries)) {
        ++retries
        continue
      }

      val paths = WorkerPaths(worker.workerId).apply { cleanup() }
      var workerStopped = false
      try {
        val payload = execute(worker, command, paths) { workerStopped = true }
        paths.cleanup()
        returnWorker(worker)
        return payload
      } catch (e: Throwable) {
        paths.cleanup()
        if (!workerStopped) returnWorker(worker)
        throw e
      }
    }

    throw IllegalStateException("Pool is closed")
  }

  private sealed class AcquireAction {
    data class UseIdle(val worker: RunningWorker) : AcquireAction()
    data class StartStopped(val sw: StoppedWorker) : AcquireAction()
    data class Evict(val victim: RunningWorker) : AcquireAction()
    data object Wait : AcquireAction()
  }

  private suspend fun acquireWorker(env: TaskEnvironment): RunningWorker {
    val descriptor = env.descriptor
    while (true) {
      val action = mutex.withLock {
        // 1. Look for idle worker with matching descriptor
        val matched = findIdleWorker(descriptor)
        if (matched != null) {
          busy.add(matched)
          return@withLock AcquireAction.UseIdle(matched)
        }

        // 2. If total capacity allows, create a new stopped worker
        if (totalWorkers < config.workerCount) {
          val sw = StoppedWorker(runtimes.create())
          totalWorkers++
          stopped.addLast(sw)
        }

        // 3. Try starting a stopped worker
        if (stopped.isNotEmpty()) {
          val sw = stopped.removeFirst()
          return@withLock AcquireAction.StartStopped(sw)
        }

        // 4. Evict oldest idle worker with wrong descriptor
        if (idle.isNotEmpty()) {
          val victim = idle.removeFirst()
          return@withLock AcquireAction.Evict(victim)
        }

        // 5. All workers busy, wait for a slot
        log.debug("All workers busy, waiting for freed slot")
        AcquireAction.Wait
      }

      when (action) {
        is AcquireAction.UseIdle -> {
          log.debug("Acquired idle worker ${action.worker.workerId} (descriptor=$descriptor)")
          return action.worker
        }
        is AcquireAction.StartStopped -> {
          return startAndAcquire(action.sw, env)
        }
        is AcquireAction.Evict -> {
          return evictAndReplace(action.victim, env)
        }
        is AcquireAction.Wait -> {
          freedSlot.receive()
        }
      }
    }
  }

  private fun findIdleWorker(descriptor: String): RunningWorker? {
    if (descriptor.isNotEmpty()) {
      val iter = idle.iterator()
      while (iter.hasNext()) {
        val w = iter.next()
        if (w.descriptor == descriptor) {
          iter.remove()
          return w
        }
      }
      return null
    }
    // No special needs — prefer unbound workers to avoid stealing from tasks with extras
    val iter = idle.iterator()
    while (iter.hasNext()) {
      val w = iter.next()
      if (w.descriptor.isEmpty()) {
        iter.remove()
        return w
      }
    }
    return if (idle.isNotEmpty()) idle.removeLast() else null
  }

  private suspend fun startAndAcquire(sw: StoppedWorker, env: TaskEnvironment): RunningWorker {
    val worker = try {
      val workerDir = WorkerPaths(sw.workerId).envDir
      val launch = env.install(workerDir)
      val w = sw.run(transport, launch)
      w.bind(env.descriptor)
      w
    } catch (e: Exception) {
      log.warn("Failed to start worker: ${e.message}", e)
      mutex.withLock {
        stopped.addLast(StoppedWorker(runtimes.create()))
      }
      throw e
    }
    mutex.withLock { busy.add(worker) }
    log.debug("Started and acquired worker ${worker.workerId} (descriptor=${env.descriptor})")
    return worker
  }

  private suspend fun evictAndReplace(victim: RunningWorker, env: TaskEnvironment): RunningWorker {
    log.debug("Evicting idle worker ${victim.workerId} for descriptor=${env.descriptor}")
    val sw = victim.stop()
    return startAndAcquire(sw, env)
  }

  private suspend fun returnWorker(worker: RunningWorker) {
    mutex.withLock {
      busy.remove(worker)
      idle.addLast(worker)
    }
    freedSlot.trySend(Unit)
  }

  private suspend fun recycleWorker(worker: RunningWorker) {
    mutex.withLock {
      busy.remove(worker)
      stopped.addLast(worker.stop())
    }
    freedSlot.trySend(Unit)
  }

  private suspend fun ensureAlive(worker: RunningWorker, attempt: Int) = if (!worker.alive()) {
    log.warn("Worker ${worker.workerId} is not alive, recycling")
    recycleWorker(worker)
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
        recycleWorker(worker)
        onWorkerStopped()
      }
      throw e
    } catch (e: StatusException) {
      recycleWorker(worker)
      onWorkerStopped()
      if (e.status.code == Status.Code.DEADLINE_EXCEEDED) {
        log.warn("Worker ${worker.workerId} timed out after ${config.executionTimeout}")
        throw RuntimeException("Worker execution timed out after ${config.executionTimeout}", e)
      }
      log.warn("Worker ${worker.workerId} failed to execute", e)
      throw e
    } catch (e: Exception) {
      log.warn("Worker ${worker.workerId} failed to execute", e)
      recycleWorker(worker)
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
    mutex.withLock {
      val iter = idle.iterator()
      while (iter.hasNext()) {
        val worker = iter.next()
        if (worker.idlePeriod() > config.idleTimeout) {
          log.debug("Stopping idle worker ${worker.workerId}")
          iter.remove()
          stopped.addLast(worker.stop())
        }
      }
    }
  }

  override fun close() = runBlocking {
    log.info("Shutting down worker pool")
    closed.set(true)
    stopperJob?.cancelAndJoin()

    mutex.withLock {
      log.info("Stopping ${idle.size} idle + ${busy.size} busy + ${stopped.size} stopped workers")
      for (worker in idle) {
        worker.stop()
      }
      idle.clear()

      for (worker in busy) {
        worker.stop()
      }
      busy.clear()

      for (sw in stopped) {
        sw.stop()
      }
      stopped.clear()

      totalWorkers = 0
    }

    freedSlot.close()

    if (started.get()) {
      transport.close()
    }

    scope.cancel()
    log.info("Worker pool shut down")
  }
}
