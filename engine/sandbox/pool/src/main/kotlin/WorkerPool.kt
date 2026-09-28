package org.jetbrains.ifed.engine.sandbox.pool

import io.grpc.Status
import io.grpc.StatusException
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedReceiveChannelException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.time.delay
import org.jetbrains.ifed.common.std.SandboxError
import org.jetbrains.ifed.engine.api.common.*
import org.jetbrains.ifed.sandbox.CommandType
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
  // true (default) recycles workers per tenant (secure); false reuses them across tasks (faster, INSECURE).
  val tenantIsolation: Boolean = true,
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
    private val STARTUP_DRAIN_TIMEOUT = Duration.ofSeconds(30)
  }

  private val mutex = Mutex()
  private val idle = ArrayDeque<RunningWorker>()
  private val stopped = ArrayDeque<StoppedWorker>()
  private val busy = mutableSetOf<RunningWorker>()
  // Total runtimes owned by the pool (idle + busy + stopped + in-flight being started)
  private var totalWorkers = 0
  // Workers taken out of `stopped`/`idle` but not yet in `busy` sit in no collection at all, so
  // close() has to wait for them rather than sweep past them.
  private var starting = 0
  private val startupDone = Channel<Unit>(Channel.UNLIMITED)
  private val freedSlot = Channel<Unit>(Channel.UNLIMITED)
  private var stopperJob: Job? = null
  private val started = AtomicBoolean(false)
  private val closed = AtomicBoolean(false)
  private lateinit var transport: WorkerTransport

  suspend fun start() {
    if (!started.compareAndSet(false, true)) {
      // the factory starts the pool for diagnostics, the runtime starts it again: a second call is expected
      log.debug("Pool already started")
      return
    }
    transport = WorkerTransport()
    log.info("Initialized worker pool (capacity=${config.workerCount}, on-demand)")
    if (!config.tenantIsolation) log.warn("TENANT ISOLATION DISABLED: workers reused across tasks with no recycle — INSECURE, do not use in a multi-tenant deployment")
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
  suspend fun post(
    command: WorkerCommand,
    env: TaskEnvironment = NoopTaskEnvironment,
    affinityKey: String,
  ): ByteArray {
    if (closed.get()) throw ClosedReceiveChannelException("Pool is closed")
    check(started.get()) { "Pool not started" }
    var retries = 0
    while (currentCoroutineContext().isActive) {
      if (closed.get()) throw ClosedReceiveChannelException("Pool is closed")
      val worker = acquireWorker(env, affinityKey)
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

  private suspend fun acquireWorker(env: TaskEnvironment, affinityKey: String): RunningWorker {
    val descriptor = env.descriptor
    while (true) {
      val action = mutex.withLock {
        // 1. Look for idle worker matching this task (descriptor + affinity)
        val matched = findIdleWorker(descriptor, affinityKey)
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
          starting++
          return@withLock AcquireAction.StartStopped(sw)
        }

        // 4. Evict oldest idle worker with wrong descriptor
        if (idle.isNotEmpty()) {
          val victim = idle.removeFirst()
          starting++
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
          return startAndAcquire(action.sw, env, affinityKey)
        }
        is AcquireAction.Evict -> {
          return evictAndReplace(action.victim, env, affinityKey)
        }
        is AcquireAction.Wait -> {
          freedSlot.receive()
        }
      }
    }
  }

  // Same-task reuse; cross-task workers go to the evict/recycle path — unless tenant isolation is off,
  // which reuses them across tenants by descriptor alone (INSECURE, no recycle).
  private fun findIdleWorker(descriptor: String, affinityKey: String): RunningWorker? {
    val ignoreAffinity = !config.tenantIsolation
    if (descriptor.isNotEmpty()) {
      val iter = idle.iterator()
      while (iter.hasNext()) {
        val w = iter.next()
        if (w.descriptor == descriptor && (ignoreAffinity || w.affinityKey == affinityKey)) {
          iter.remove()
          return w
        }
      }
      return null
    }
    // No special needs — prefer unbound workers of the same task to avoid stealing from tasks with extras
    val iter = idle.iterator()
    while (iter.hasNext()) {
      val w = iter.next()
      if (w.descriptor.isEmpty() && (ignoreAffinity || w.affinityKey == affinityKey)) {
        iter.remove()
        return w
      }
    }
    val fallback = idle.lastOrNull { ignoreAffinity || it.affinityKey == affinityKey } ?: return null
    idle.remove(fallback)
    return fallback
  }

  private suspend fun startAndAcquire(sw: StoppedWorker, env: TaskEnvironment, affinityKey: String): RunningWorker {
    val worker = try {
      sw.run(transport, env, affinityKey)
    } catch (e: Exception) {
      log.warn("Failed to start worker: ${e.message}", e)
      withContext(NonCancellable) {
        try { sw.stop() } catch (ce: Exception) { log.warn("Failed to stop worker after startup failure: {}", ce.message) }
        try { env.close() } catch (ce: Exception) { log.warn("Failed to close env on worker start failure: {}", ce.message) }
        mutex.withLock {
          starting--
          stopped.addLast(StoppedWorker(runtimes.create()))
        }
        startupDone.trySend(Unit)
      }
      throw e
    }

    val accepted = mutex.withLock {
      starting--
      val accept = !closed.get()
      if (accept) busy.add(worker)
      accept
    }
    startupDone.trySend(Unit)
    if (!accepted) {
      // The pool closed while this worker was coming up, so its sweep never saw it.
      log.info("Pool closed while worker ${worker.workerId} was starting, stopping it")
      worker.stop()
      throw ClosedReceiveChannelException("Pool is closed")
    }
    log.debug("Started and acquired worker ${worker.workerId} (descriptor=${env.descriptor})")
    return worker
  }

  private suspend fun evictAndReplace(victim: RunningWorker, env: TaskEnvironment, affinityKey: String): RunningWorker {
    log.debug("Recycling idle worker ${victim.workerId} for descriptor=${env.descriptor} task=$affinityKey")
    val sw = try {
      victim.stop()
    } catch (e: Exception) {
      // The startup this eviction was counted against never happens, so release it.
      mutex.withLock { starting-- }
      startupDone.trySend(Unit)
      throw e
    }
    return startAndAcquire(sw, env, affinityKey)
  }

  private suspend fun returnWorker(worker: RunningWorker) {
    mutex.withLock {
      busy.remove(worker)
      idle.addLast(worker)
    }
    freedSlot.trySend(Unit)
  }

  private suspend fun recycleWorker(worker: RunningWorker) = mutex.withLock {
    busy.remove(worker)
    val stoppedWorker = worker.stop()
    val memoryFailure = worker.memoryFailure()
    stopped.addLast(stoppedWorker)
    freedSlot.trySend(Unit)
    memoryFailure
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
    } catch (e: Exception) {
      log.warn("Worker ${worker.workerId} failed to execute", e)
      val memoryFailure = worker.memoryFailure()
      val wasAlive = worker.alive()
      val stoppedMemoryFailure = recycleWorker(worker)
      onWorkerStopped()
      if (request.commandType == CommandType.CT_FEDERATE) {
        val reason = when {
          memoryFailure != null || stoppedMemoryFailure != null -> FailureReason.WORKER_OOM_KILLED
          Status.fromThrowable(e).code == Status.Code.DEADLINE_EXCEEDED -> FailureReason.EXECUTION_DEADLINE_EXCEEDED
          wasAlive -> FailureReason.WORKER_CONNECTION_LOST
          else -> FailureReason.WORKER_EXIT_UNKNOWN
        }
        throw ExecutionFailure(reason, worker.lastStage, e)
      }
      (memoryFailure ?: stoppedMemoryFailure)?.let { throw it }
      if (e is StatusException && e.status.code == Status.Code.DEADLINE_EXCEEDED) {
        throw RuntimeException("Worker execution timed out after ${config.executionTimeout}", e)
      }
      throw e
    }

    if (response.hasFailure() && response.failure.reason == FailureReason.ALLOCATION_FAILED.name) {
      recycleWorker(worker)
      onWorkerStopped()
    }
    val payload = checkResponse(response)
    command.done()
    log.debug("Worker ${worker.workerId} executed command")
    return payload
  }

  private fun checkResponse(response: ExecuteResponse): ByteArray {
    if (response.hasFailure()) {
      val reason = FailureReason.entries.find { it.name == response.failure.reason } ?: FailureReason.UNKNOWN
      val stage = ExecutionStage.entries.find { it.name == response.failure.stage } ?: ExecutionStage.UNKNOWN
      throw ExecutionFailure(reason, stage, context = decodeFailureContext(response.failure.contextJson))
    }
    if (response.error.isNotEmpty()) {
      throw RuntimeException("${SandboxError.WORKER_EXEC_PREFIX}${response.error}")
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

    // Startups in flight are in no collection, so the sweep below cannot reach them. Each one now
    // either lands in `busy` and gets swept, or stops itself on seeing `closed`.
    val drained = withTimeoutOrNull(STARTUP_DRAIN_TIMEOUT.toMillis()) {
      while (mutex.withLock { starting } > 0) startupDone.receive()
    }
    if (drained == null) log.warn("Timed out draining in-flight worker startups; they stop themselves")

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
    startupDone.close()

    if (started.get()) {
      transport.close()
    }

    scope.cancel()
    log.info("Worker pool shut down")
  }
}
