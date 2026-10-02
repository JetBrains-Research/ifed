package org.jetbrains.ifed.engine.sandbox.pool

import org.jetbrains.ifed.engine.api.common.decodeWarnings
import org.jetbrains.ifed.engine.api.common.ExecutionWarnings

import io.grpc.ManagedChannel
import io.grpc.netty.NettyChannelBuilder
import io.netty.channel.unix.DomainSocketAddress
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect
import org.jetbrains.ifed.engine.api.common.ExecutionStage
import org.jetbrains.ifed.engine.api.server.TaskEnvironment
import org.jetbrains.ifed.engine.sandbox.api.*
import org.jetbrains.ifed.engine.sandbox.common.WorkerPaths
import org.jetbrains.ifed.engine.sandbox.common.WorkerTransport
import org.jetbrains.ifed.sandbox.*
import java.time.Duration
import java.time.Instant
import java.util.concurrent.TimeUnit

internal enum class Retirement { RECYCLE, DISCARD }

internal sealed interface WorkerState {
  data object Stopped : WorkerState
  data class Idle(val since: Instant = Instant.now()) : WorkerState
  class Leased : WorkerState
  sealed class Operation(val reservesCapacity: Boolean) : WorkerState {
    val completed = CompletableDeferred<Unit>()
  }
  class Starting : Operation(true)
  class Finishing(reservesCapacity: Boolean) : Operation(reservesCapacity)
  data class CleanupPending(val outcome: WorkerStopOutcome, val retirement: Retirement) : WorkerState
}

internal val WorkerState.reservesCapacity: Boolean get() = when (this) {
  is WorkerState.CleanupPending -> outcome is WorkerStopOutcome.TerminationUnconfirmed
  is WorkerState.Operation -> reservesCapacity
  else -> true
}

internal data class RetirementResult(val outcome: WorkerStopOutcome, val memoryFailure: WorkerMemoryLimitException?) {
  val error: Throwable? get() = when (outcome) {
    WorkerStopOutcome.Complete -> null
    is WorkerStopOutcome.CleanupPending -> outcome.error
    is WorkerStopOutcome.TerminationUnconfirmed -> outcome.error
  }
}

internal class WorkerEntry(factory: WorkerRuntimeFactory) {
  private val ownedRuntime = lazy { factory.create() }
  val runtime: WorkerRuntime get() = ownedRuntime.value
  val workerId: String get() = runtime.workerId
  val paths by lazy { WorkerPaths(workerId) }
  var state: WorkerState = WorkerState.Stopped
  var affinityKey = ""
    private set
  var descriptor = ""
    private set
  var lastStage = ExecutionStage.UNKNOWN
    private set
  private var environment: TaskEnvironment? = null
  private var channel: ManagedChannel? = null

  suspend fun start(transport: WorkerTransport, env: TaskEnvironment, affinity: String) = withContext(Dispatchers.IO) {
    environment = env
    descriptor = env.descriptor
    affinityKey = affinity
    val socket = runtime.start(env.install(paths.envDir))
    channel = NettyChannelBuilder.forAddress(DomainSocketAddress(socket.toFile()))
      .eventLoopGroup(transport.eventLoopGroup)
      .channelType(transport.clientChannelType)
      .usePlaintext()
      .build()
  }

  suspend fun execute(request: ExecuteRequest, timeout: Duration): ExecuteResponse {
    val stub = SandboxEngineGrpcKt.SandboxEngineCoroutineStub(checkNotNull(channel))
      .withDeadlineAfter(timeout.toMillis(), TimeUnit.MILLISECONDS)
    lastStage = ExecutionStage.STARTING
    if (request.commandType != CommandType.CT_FEDERATE) return stub.execute(request)
    var result: ExecuteResponse? = null
    stub.executeTracked(request).collect { event ->
      check(result == null) { "Worker sent an event after completion" }
      when (event.eventCase) {
        ExecutionEvent.EventCase.STAGE -> lastStage = ExecutionStage.entries.find { it.name == event.stage } ?: ExecutionStage.UNKNOWN
        ExecutionEvent.EventCase.RESULT -> result = event.result
        else -> error("Invalid worker event")
      }
    }
    return checkNotNull(result) { "Worker response missing" }.also { response ->
      decodeWarnings(response.warningsJson)
        .forEach(ExecutionWarnings::report)
    }
  }

  suspend fun retire(): RetirementResult {
    var failure: Throwable? = null
    fun attempt(action: () -> Unit) {
      try { action() } catch (error: Throwable) {
        if (failure == null) failure = error
        else if (failure !== error) failure!!.addSuppressed(error)
      }
    }
    channel?.let { connection ->
      attempt {
        connection.shutdownNow()
        check(connection.awaitTermination(2, TimeUnit.SECONDS)) { "Worker channel did not terminate" }
        channel = null
      }
    }
    val outcome = if (ownedRuntime.isInitialized()) runtime.stopOutcome() else WorkerStopOutcome.Complete
    var memory: WorkerMemoryLimitException? = null
    if (ownedRuntime.isInitialized()) attempt { memory = runtime.memoryFailure() }
    if (outcome !is WorkerStopOutcome.TerminationUnconfirmed) {
      if (ownedRuntime.isInitialized()) attempt { paths.cleanup() }
      environment?.let { env -> attempt { env.close(); environment = null } }
    }
    val error = when (outcome) {
      WorkerStopOutcome.Complete -> failure
      is WorkerStopOutcome.CleanupPending -> outcome.error
      is WorkerStopOutcome.TerminationUnconfirmed -> outcome.error
    }
    if (error != null && failure != null && error !== failure) error.addSuppressed(failure!!)
    val result = when {
      outcome is WorkerStopOutcome.TerminationUnconfirmed -> outcome
      error != null -> WorkerStopOutcome.CleanupPending(error)
      else -> WorkerStopOutcome.Complete
    }
    return RetirementResult(result, memory)
  }
}
