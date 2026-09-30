package org.jetbrains.ifed.engine.sandbox.pool

import io.grpc.ManagedChannel
import kotlinx.coroutines.flow.collect
import org.jetbrains.ifed.engine.api.common.ExecutionStage
import org.jetbrains.ifed.sandbox.CommandType
import org.jetbrains.ifed.sandbox.ExecutionEvent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.ifed.engine.api.server.TaskEnvironment
import org.jetbrains.ifed.engine.sandbox.api.WorkerRuntime
import org.jetbrains.ifed.sandbox.ExecuteRequest
import org.jetbrains.ifed.sandbox.ExecuteResponse
import org.jetbrains.ifed.sandbox.SandboxEngineGrpcKt
import org.slf4j.LoggerFactory
import java.time.Duration
import java.time.Instant
import java.util.concurrent.TimeUnit

class RunningWorker(
  private val channel: ManagedChannel,
  private val stub: SandboxEngineGrpcKt.SandboxEngineCoroutineStub,
  private val runtime: WorkerRuntime,
  val env: TaskEnvironment,
  // Owning task; a worker is reused in place only within the same task (see WorkerPool.findIdleWorker).
  val affinityKey: String,
) {
  companion object {
    private val log = LoggerFactory.getLogger(RunningWorker::class.java)
  }

  val workerId = runtime.workerId
  val descriptor: String = env.descriptor
  private var lastAccessTime = Instant.now()

  var lastStage: ExecutionStage = ExecutionStage.UNKNOWN
    private set

  fun alive() = runtime.alive()
  fun memoryFailure() = runtime.memoryFailure()
  suspend fun execute(request: ExecuteRequest, timeout: Duration? = null): ExecuteResponse {
    val effectiveStub = if (timeout != null) {
      stub.withDeadlineAfter(timeout.toMillis(), TimeUnit.MILLISECONDS)
    } else {
      stub
    }
    lastStage = ExecutionStage.STARTING
    val response = if (request.commandType == CommandType.CT_FEDERATE) {
      var result: ExecuteResponse? = null
      effectiveStub.executeTracked(request).collect { event ->
        check(result == null) { "Worker sent an event after completion" }
        when (event.eventCase) {
          ExecutionEvent.EventCase.STAGE -> {
            lastStage = ExecutionStage.entries.find { it.name == event.stage } ?: ExecutionStage.UNKNOWN
          }
          ExecutionEvent.EventCase.RESULT -> result = event.result
          else -> error("Invalid worker event")
        }
      }
      checkNotNull(result) { "Worker response missing" }
    } else effectiveStub.execute(request)
    return response.also {
      lastAccessTime = Instant.now()
    }
  }

  fun idlePeriod(): Duration = Duration.between(lastAccessTime, Instant.now())

  suspend fun stop() = withContext(Dispatchers.IO) {
    try {
      channel.shutdownNow()
      channel.awaitTermination(2, TimeUnit.SECONDS)
    } catch (e: Exception) {
      log.warn("Worker ${runtime.workerId}: error shutting down channel: ${e.message}")
    }

    try {
      runtime.stop()
    } finally {
      try {
        env.close()
      } catch (e: Exception) {
        log.warn("Worker ${runtime.workerId}: error closing environment: ${e.message}")
      }
    }
    return@withContext StoppedWorker(runtime)
  }
}
