package org.jetbrains.ifed.engine.sandbox.pool

import io.grpc.ManagedChannel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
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
) {
  companion object {
    private val log = LoggerFactory.getLogger(RunningWorker::class.java)
  }

  val workerId = runtime.workerId
  private var lastAccessTime = Instant.now()

  var descriptor: String = ""
    private set

  fun bind(descriptor: String) {
    this.descriptor = descriptor
  }

  fun alive() = runtime.alive()
  suspend fun execute(request: ExecuteRequest, timeout: Duration? = null): ExecuteResponse {
    val effectiveStub = if (timeout != null) {
      stub.withDeadlineAfter(timeout.toMillis(), TimeUnit.MILLISECONDS)
    } else {
      stub
    }
    return effectiveStub.execute(request).also {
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

    runtime.stop()
    return@withContext StoppedWorker(runtime)
  }
}
