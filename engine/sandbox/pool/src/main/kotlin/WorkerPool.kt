package org.jetbrains.ifed.engine.sandbox.pool

import io.grpc.Status
import io.grpc.StatusException
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.ClosedReceiveChannelException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.time.delay
import org.jetbrains.ifed.common.std.SandboxError
import org.jetbrains.ifed.engine.api.common.*
import org.jetbrains.ifed.engine.api.server.NoopTaskEnvironment
import org.jetbrains.ifed.engine.api.server.TaskEnvironment
import org.jetbrains.ifed.engine.sandbox.api.*
import org.jetbrains.ifed.engine.sandbox.common.WorkerTransport
import org.jetbrains.ifed.sandbox.*
import org.slf4j.LoggerFactory
import java.nio.file.Path
import java.time.Duration
import java.time.Instant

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
    private val log = LoggerFactory.getLogger(WorkerPool::class.java)
    private val DRAIN_TIMEOUT = Duration.ofSeconds(30)
  }

  private val mutex = Mutex()
  private val closeMutex = Mutex()
  private val workers = linkedSetOf<WorkerEntry>()
  private var changed = CompletableDeferred<Unit>()
  private var closed = false
  private var transport: WorkerTransport? = null
  private var stopperJob: Job? = null

  suspend fun start() = mutex.withLock {
    if (closed) throw ClosedReceiveChannelException("Pool is closed")
    if (transport != null) return@withLock
    transport = WorkerTransport()
    if (!config.tenantIsolation) log.warn("TENANT ISOLATION DISABLED: workers reused across tasks — INSECURE in a multi-tenant deployment")
    stopperJob = scope.launch {
      while (currentCoroutineContext().isActive) {
        delay(config.idleTimeout)
        try { stopIdle() }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { log.error("Error in stopper routine", e) }
      }
    }
    log.info("Initialized worker pool (capacity=${config.workerCount}, on-demand)")
  }

  private data class Claim(val worker: WorkerEntry, val state: WorkerState)
  private sealed interface Acquisition {
    data class Use(val claim: Claim) : Acquisition
    data class Start(val claim: Claim) : Acquisition
    data class Retire(val claim: Claim, val retirement: Retirement) : Acquisition
    data class Wait(val changed: Deferred<Unit>) : Acquisition
  }

  private fun claim(worker: WorkerEntry, state: WorkerState): Claim {
    worker.state = state
    return Claim(worker, state)
  }

  // All ownership changes complete their operation and wake waiters at this boundary.
  private fun publish(claim: Claim, state: WorkerState?) {
    check(claim.worker.state === claim.state)
    if (state == null) workers.remove(claim.worker) else claim.worker.state = state
    (claim.state as? WorkerState.Operation)?.completed?.complete(Unit)
    changed.complete(Unit)
    changed = CompletableDeferred()
  }

  private suspend fun acquire(env: TaskEnvironment, affinity: String): Claim {
    while (true) {
      currentCoroutineContext().ensureActive()
      val action = mutex.withLock {
        if (closed) throw ClosedReceiveChannelException("Pool is closed")
        check(transport != null) { "Pool not started" }
        val idle = workers.filter { it.state is WorkerState.Idle }
          .sortedBy { (it.state as WorkerState.Idle).since }
        val compatible = idle.filter { !config.tenantIsolation || it.affinityKey == affinity }
        val matched = compatible.firstOrNull { it.descriptor == env.descriptor }
          ?: if (env.descriptor.isEmpty()) compatible.lastOrNull() else null
        if (matched != null) return@withLock Acquisition.Use(claim(matched, WorkerState.Leased()))
        val stopped = workers.firstOrNull { it.state == WorkerState.Stopped }
        if (stopped != null) return@withLock Acquisition.Start(claim(stopped, WorkerState.Starting()))
        if (workers.count { it.state.reservesCapacity } < config.workerCount) {
          val worker = WorkerEntry(runtimes)
          workers.add(worker)
          return@withLock Acquisition.Start(claim(worker, WorkerState.Starting()))
        }
        idle.firstOrNull()?.let {
          return@withLock Acquisition.Retire(claim(it, WorkerState.Finishing(true)), Retirement.RECYCLE)
        }
        workers.firstOrNull { it.state is WorkerState.CleanupPending && it.state.reservesCapacity }?.let {
          val retirement = (it.state as WorkerState.CleanupPending).retirement
          return@withLock Acquisition.Retire(claim(it, WorkerState.Finishing(true)), retirement)
        }
        Acquisition.Wait(changed)
      }
      when (action) {
        is Acquisition.Use -> return action.claim
        is Acquisition.Start -> return start(action.claim, env, affinity)
        is Acquisition.Retire -> retire(action.claim, action.retirement).error?.let { throw it }
        is Acquisition.Wait -> action.changed.await()
      }
    }
  }

  private suspend fun start(claim: Claim, env: TaskEnvironment, affinity: String): Claim {
    try {
      claim.worker.start(checkNotNull(transport), env, affinity)
      currentCoroutineContext().ensureActive()
      val lease = withContext(NonCancellable) {
        mutex.withLock {
          if (closed) null else {
            val state = WorkerState.Leased()
            publish(claim, state)
            Claim(claim.worker, state)
          }
        }
      }
      if (lease != null) return lease
      throw ClosedReceiveChannelException("Pool is closed")
    } catch (error: Throwable) {
      val cleanup = withContext(NonCancellable) { retire(claim, Retirement.DISCARD).error }
      if (cleanup != null && cleanup !== error) error.addSuppressed(cleanup)
      throw error
    }
  }

  private suspend fun retire(claim: Claim, retirement: Retirement): RetirementResult {
    var completed: RetirementResult? = null
    try {
      // Retain the result even if cancellation interrupts the return from the IO dispatcher.
      withContext(Dispatchers.IO) { completed = claim.worker.retire() }
    } catch (error: Throwable) {
      if (completed == null) completed = RetirementResult(WorkerStopOutcome.TerminationUnconfirmed(error), null)
    }
    val stopped = checkNotNull(completed)
    val result = if (!claim.state.reservesCapacity && stopped.outcome is WorkerStopOutcome.TerminationUnconfirmed)
      stopped.copy(outcome = WorkerStopOutcome.CleanupPending(stopped.outcome.error)) else stopped
    withContext(NonCancellable) { mutex.withLock {
      val next = when (result.outcome) {
        WorkerStopOutcome.Complete -> if (!closed && retirement == Retirement.RECYCLE && claim.state.reservesCapacity)
          WorkerState.Stopped else null
        else -> WorkerState.CleanupPending(result.outcome, retirement)
      }
      publish(claim, next)
    } }
    return result
  }

  private enum class Completion { REUSE, RECYCLE, DISCARD }

  private suspend fun finish(lease: Claim, completion: Completion): RetirementResult? = withContext(NonCancellable) {
    val claim = mutex.withLock {
      if (lease.worker !in workers || lease.worker.state !== lease.state) null
      else claim(lease.worker, WorkerState.Finishing(true))
    } ?: return@withContext null
    var cleanup: Throwable? = null
    if (completion == Completion.REUSE) {
      try { claim.worker.paths.cleanup() } catch (error: Throwable) { cleanup = error }
      if (cleanup == null) {
        val reused = mutex.withLock {
          if (closed) false else { publish(claim, WorkerState.Idle()); true }
        }
        if (reused) return@withContext null
      }
    }
    val retirement = if (completion == Completion.DISCARD || cleanup != null) Retirement.DISCARD else Retirement.RECYCLE
    val result = retire(claim, retirement)
    if (cleanup == null) result else {
      result.error?.let { if (it !== cleanup) cleanup.addSuppressed(it) }
      RetirementResult(WorkerStopOutcome.CleanupPending(cleanup), result.memoryFailure)
    }
  }

  suspend fun post(command: WorkerCommand, env: TaskEnvironment = NoopTaskEnvironment, affinityKey: String): ByteArray {
    var retries = 0
    while (true) {
      val lease = acquire(env, affinityKey)
      val worker = lease.worker
      var completion = Completion.RECYCLE
      var failure: Throwable? = null
      var evidence: ExecutionEvidence? = null
      try {
        if (!worker.runtime.alive()) {
          if (retries++ > config.workerCount) error("All workers are dead, giving up after ${retries - 1} retries")
          continue
        }
        completion = Completion.DISCARD
        worker.paths.cleanup()
        completion = Completion.REUSE
        val request = command.makeRequest(worker.paths.inputDir, worker.paths.outputDir)
        val response = try {
          worker.execute(request, config.executionTimeout)
        } catch (error: Throwable) {
          completion = Completion.RECYCLE
          evidence = executionEvidence(worker, request, error)
          throw error
        }
        if (response.hasFailure() && response.failure.reason == FailureReason.ALLOCATION_FAILED.name) completion = Completion.RECYCLE
        val payload = checkResponse(response)
        command.done()
        return payload
      } catch (error: Throwable) {
        failure = error
        if (error is CancellationException) completion = Completion.RECYCLE
      } finally {
        val result = finish(lease, completion)
        val error = failure?.let { evidence?.diagnose(it, result?.memoryFailure, config.executionTimeout) ?: it }
        val cleanup = result?.error
        if (error != null) {
          if (cleanup != null && cleanup !== error) error.addSuppressed(cleanup)
          throw error
        }
        if (cleanup != null) throw cleanup
      }
    }
  }

  private data class ExecutionEvidence(val federate: Boolean, val stage: ExecutionStage, val alive: Boolean, val memory: WorkerMemoryLimitException?) {
    fun diagnose(error: Throwable, stoppedMemory: WorkerMemoryLimitException?, timeout: Duration): Throwable {
      if (error is CancellationException) return error
      val memoryFailure = memory ?: stoppedMemory
      if (federate) {
        val reason = when {
          memoryFailure != null -> FailureReason.WORKER_OOM_KILLED
          Status.fromThrowable(error).code == Status.Code.DEADLINE_EXCEEDED -> FailureReason.EXECUTION_DEADLINE_EXCEEDED
          alive -> FailureReason.WORKER_CONNECTION_LOST
          else -> FailureReason.WORKER_EXIT_UNKNOWN
        }
        return ExecutionFailure(reason, stage, error)
      }
      if (memoryFailure != null) return memoryFailure
      if (error is StatusException && error.status.code == Status.Code.DEADLINE_EXCEEDED) {
        return RuntimeException("Worker execution timed out after $timeout", error)
      }
      return error
    }
  }

  private fun executionEvidence(worker: WorkerEntry, request: ExecuteRequest, primary: Throwable): ExecutionEvidence {
    fun <T> observe(fallback: T, action: () -> T): T = try { action() } catch (error: Throwable) {
      if (error !== primary) primary.addSuppressed(error)
      fallback
    }
    return ExecutionEvidence(request.commandType == CommandType.CT_FEDERATE, worker.lastStage,
      observe(false) { worker.runtime.alive() }, observe(null) { worker.runtime.memoryFailure() })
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
    val snapshot = mutex.withLock { if (closed) emptyList() else workers.toList() }
    for (worker in snapshot) {
      currentCoroutineContext().ensureActive()
      val action = mutex.withLock {
        if (closed || worker !in workers) return@withLock null
        when (val state = worker.state) {
          is WorkerState.Idle -> if (Duration.between(state.since, Instant.now()) > config.idleTimeout)
            claim(worker, WorkerState.Finishing(true)) to Retirement.RECYCLE else null
          is WorkerState.CleanupPending -> if (!state.reservesCapacity)
            claim(worker, WorkerState.Finishing(false)) to state.retirement else null
          else -> null
        }
      } ?: continue
      retire(action.first, action.second).error?.let { log.warn("Failed to clean up worker", it) }
    }
  }

  override fun close(): Unit = runBlocking {
    closeMutex.withLock {
      mutex.withLock { closed = true; changed.complete(Unit) }
      var failure: Throwable? = null
      fun record(error: Throwable) {
        if (failure == null) failure = error
        else if (failure !== error) failure!!.addSuppressed(error)
      }
      try {
        stopperJob?.cancel()
        try {
          val drained = withTimeoutOrNull(DRAIN_TIMEOUT.toMillis()) {
            stopperJob?.join()
            while (true) {
              val operations = mutex.withLock { workers.mapNotNull { it.state as? WorkerState.Operation } }
              if (operations.isEmpty()) break
              operations.forEach { it.completed.await() }
            }
          }
          if (drained == null) log.warn("Timed out draining worker lifecycle operations; they retain cleanup ownership")
        } catch (error: Throwable) { record(error) }
        val snapshot = mutex.withLock { workers.toList() }
        for (worker in snapshot) {
          val claim = mutex.withLock {
            if (worker !in workers || worker.state is WorkerState.Operation) null
            else claim(worker, WorkerState.Finishing(worker.state.reservesCapacity))
          } ?: continue
          retire(claim, Retirement.DISCARD).error?.let(::record)
        }
      } finally {
        try { transport?.close() } catch (error: Throwable) { record(error) }
        finally { scope.cancel() }
      }
      failure?.let { throw it }
    }
  }
}
