package org.jetbrains.ifed.engine.sandbox.pool

import io.grpc.Status
import io.grpc.StatusException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.flow
import org.jetbrains.ifed.engine.api.common.*
import org.jetbrains.ifed.sandbox.CommandType
import org.jetbrains.ifed.sandbox.ExecutionEvent
import org.jetbrains.ifed.engine.api.server.LaunchConfig
import org.jetbrains.ifed.engine.sandbox.api.WorkerMemoryLimitException
import org.jetbrains.ifed.engine.sandbox.api.WorkerRuntime
import org.jetbrains.ifed.engine.sandbox.api.WorkerRuntimeFactory
import org.jetbrains.ifed.engine.sandbox.worker.CoreWorkerRuntime
import org.jetbrains.ifed.sandbox.ExecuteRequest
import org.jetbrains.ifed.sandbox.ExecuteResponse
import org.jetbrains.ifed.sandbox.SandboxEngineGrpcKt
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Duration
import kotlin.test.*

class WorkerMemoryFailureTest {
  @Test
  fun `confirmed OOM replaces transport error and recycled worker recovers`(@TempDir dir: Path) = runBlocking {
    for ((index, status) in listOf(Status.UNAVAILABLE, Status.DEADLINE_EXCEEDED).withIndex()) {
      exercise(dir.resolve("oom-$index.sock"), status, confirmedOom = true)
      exercise(dir.resolve("tracked-oom-$index.sock"), status, confirmedOom = true, tracked = true)
    }
  }

  @Test
  fun `transport failure without OOM evidence retains its classification`(@TempDir dir: Path) = runBlocking {
    exercise(dir.resolve("rpc.sock"), Status.UNAVAILABLE, confirmedOom = false)
  }

  private suspend fun exercise(socket: Path, failure: Status, confirmedOom: Boolean, tracked: Boolean = false) {
    var calls = 0
    var starts = 0
    var stops = 0
    var evidence: WorkerMemoryLimitException? = null
    val service = object : SandboxEngineGrpcKt.SandboxEngineCoroutineImplBase() {
      override fun executeTracked(request: ExecuteRequest) = flow {
        emit(ExecutionEvent.newBuilder().setStage(ExecutionStage.TRAINING.name).build())
        emit(ExecutionEvent.newBuilder().setResult(execute(request)).build())
      }
      override suspend fun execute(request: ExecuteRequest): ExecuteResponse {
        calls++
        if (calls == 1) throw failure.asException()
        return ExecuteResponse.getDefaultInstance()
      }
    }
    val core = CoreWorkerRuntime(socket, "memory-test", service)
    val runtime = object : WorkerRuntime by core {
      override suspend fun start(launch: LaunchConfig): Path {
        starts++
        evidence = null
        return core.start(launch)
      }
      override suspend fun stop() {
        stops++
        core.stop()
        if (confirmedOom && calls == 1) evidence = WorkerMemoryLimitException()
      }
      override fun memoryFailure() = evidence
    }
    val factory = object : WorkerRuntimeFactory {
      override fun create() = runtime
    }
    WorkerPool(WorkerPoolConfig(workerCount = 1, idleTimeout = Duration.ofMinutes(1)), factory).use { pool ->
      pool.start()
      val command = if (tracked) object : WorkerCommand {
        override fun makeRequest(inputDir: Path, outputDir: Path) = ExecuteRequest.newBuilder()
          .setCommandType(CommandType.CT_FEDERATE).build()
        override fun done() {}
      } else TestCommand()
      if (tracked) {
        val error = assertFailsWith<ExecutionFailure> { pool.post(command, affinityKey = "") }
        assertEquals(FailureReason.WORKER_OOM_KILLED, error.reason)
        assertEquals(ExecutionStage.TRAINING, error.stage)
      } else if (confirmedOom) assertFailsWith<WorkerMemoryLimitException> { pool.post(command, affinityKey = "") }
      else assertFailsWith<StatusException> { pool.post(command, affinityKey = "") }
      assertEquals(1, stops)
      pool.post(command, affinityKey = "")
      assertEquals(2, starts)
      assertEquals(2, calls)
      assertNull(runtime.memoryFailure())
    }
  }
}
