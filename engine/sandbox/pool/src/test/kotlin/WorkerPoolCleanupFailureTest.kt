package org.jetbrains.ifed.engine.sandbox.pool

import com.google.protobuf.ByteString
import kotlinx.coroutines.*
import org.jetbrains.ifed.engine.api.common.*
import org.jetbrains.ifed.engine.api.server.LaunchConfig
import org.jetbrains.ifed.engine.api.server.TaskEnvironment
import org.jetbrains.ifed.engine.sandbox.api.WorkerRuntime
import org.jetbrains.ifed.engine.sandbox.api.WorkerCleanupException
import org.jetbrains.ifed.engine.sandbox.api.WorkerRuntimeFactory
import org.jetbrains.ifed.engine.sandbox.common.WorkerPaths
import org.jetbrains.ifed.engine.sandbox.worker.AbstractEngineService
import org.jetbrains.ifed.engine.sandbox.worker.CoreWorkerRuntime
import org.jetbrains.ifed.sandbox.CommandType
import org.jetbrains.ifed.sandbox.ExecuteRequest
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.time.Duration
import java.util.UUID
import kotlin.test.*

class WorkerPoolCleanupFailureTest {
  @ParameterizedTest
  @ValueSource(strings = ["initial", "success", "request", "execution", "completion", "cancel", "timeout", "allocation"])
  fun `cleanup failure releases capacity and preserves the primary outcome`(phase: String, @TempDir dir: Path) = runBlocking {
    val entered = CompletableDeferred<Unit>()
    val proceed = CompletableDeferred<Unit>()
    val runtimes = mutableListOf<CoreWorkerRuntime>()
    val paths = mutableListOf<WorkerPaths>()
    val stops = mutableListOf<Int>()
    var activePhase = "warmup"
    var environmentCloses = 0
    var locked: Path? = null
    val original = IllegalArgumentException("original task failure")
    fun contaminate() {
      locked = paths.first().tmpDir.resolve("locked").also {
        Files.createDirectories(it)
        Files.writeString(it.resolve("data"), "private")
        Files.setPosixFilePermissions(it, PosixFilePermissions.fromString("---------"))
      }
    }
    val service = object : AbstractEngineService() {
      override suspend fun handle(request: ExecuteRequest): ByteArray {
        if (!request.payload.isEmpty && activePhase in setOf("success", "execution", "cancel", "timeout", "allocation")) {
          contaminate()
          entered.complete(Unit)
          if (activePhase == "cancel" || activePhase == "timeout") awaitCancellation()
          proceed.await()
          if (activePhase == "allocation") throw ExecutionFailure(FailureReason.ALLOCATION_FAILED, ExecutionStage.TRAINING)
          if (activePhase == "execution") throw ExecutionFailure(FailureReason.SOURCE_EMPTY, ExecutionStage.SOURCE_PREPARATION)
        }
        return byteArrayOf(42)
      }
    }
    val factory = object : WorkerRuntimeFactory {
      override fun create(): WorkerRuntime {
        val index = runtimes.size
        val id = "cleanup-${UUID.randomUUID()}"
        val core = CoreWorkerRuntime(dir.resolve("$index.sock"), id, service)
        val workerPaths = WorkerPaths(id)
        runtimes.add(core)
        paths.add(workerPaths)
        stops.add(0)
        return object : WorkerRuntime by core {
          override suspend fun start(launch: LaunchConfig): Path {
            workerPaths.create()
            return core.start(launch)
          }
          override suspend fun stop() {
            stops[index]++
            core.stop()
            try { workerPaths.delete() } catch (error: Throwable) { throw WorkerCleanupException(error) }
          }
        }
      }
    }
    val env = object : TaskEnvironment {
      override val descriptor = "cleanup"
      override fun install(targetDir: Path) = LaunchConfig()
      override fun close() { environmentCloses++ }
    }
    fun command(failing: Boolean = false) = object : WorkerCommand {
      override fun makeRequest(inputDir: Path, outputDir: Path): ExecuteRequest {
        if (failing && phase == "request") {
          contaminate()
          throw original
        }
        return ExecuteRequest.newBuilder().setCommandType(CommandType.CT_FEDERATE)
          .setPayload(if (failing) ByteString.copyFromUtf8("fail") else ByteString.EMPTY).build()
      }
      override fun done() {
        if (failing && phase == "completion") {
          contaminate()
          throw original
        }
      }
    }
    val pool = WorkerPool(WorkerPoolConfig(1, Duration.ofMinutes(10), executionTimeout = Duration.ofSeconds(2)), factory)
    try {
      pool.start()
      pool.post(command(), env, "task")
      activePhase = phase
      if (phase == "initial") contaminate()
      var failure: Throwable? = null
      val task = launch {
        try { pool.post(command(failing = true), env, "task") }
        catch (e: Throwable) { failure = e }
      }
      val queued = if (phase in setOf("success", "execution", "cancel", "timeout", "allocation")) {
        withTimeout(5_000) { entered.await() }
        async(start = CoroutineStart.UNDISPATCHED) { pool.post(command(), env, "task") }
      } else null
      if (phase == "cancel") task.cancel()
      proceed.complete(Unit)
      withTimeout(10_000) { task.join() }
      when (phase) {
        "request", "completion" -> assertSame(original, failure)
        "execution" -> assertEquals(FailureReason.SOURCE_EMPTY, assertIs<ExecutionFailure>(failure).reason)
        "cancel" -> assertIs<CancellationException>(failure)
        "timeout" -> assertEquals(FailureReason.EXECUTION_DEADLINE_EXCEEDED, assertIs<ExecutionFailure>(failure).reason)
        "allocation" -> assertEquals(FailureReason.ALLOCATION_FAILED, assertIs<ExecutionFailure>(failure).reason)
        else -> assertIs<java.nio.file.FileSystemException>(failure)
      }
      assertTrue(assertNotNull(failure).suppressed.isNotEmpty())
      assertFalse(runtimes.first().alive())
      assertEquals(1, stops.first())
      assertEquals(1, environmentCloses)
      activePhase = "recovery"
      // Leave the failed directory unreadable to prove a fresh worker is used.
      if (queued != null) assertContentEquals(byteArrayOf(42), withTimeout(10_000) { queued.await() })
      assertContentEquals(byteArrayOf(42), withTimeout(10_000) { pool.post(command(), env, "task") })
      assertEquals(2, runtimes.size)
      assertTrue(runtimes.last().alive())
      assertEquals(0, stops.last())
    } finally {
      locked?.let { Files.setPosixFilePermissions(it, PosixFilePermissions.fromString("rwx------")) }
      pool.close()
      paths.forEach { it.delete() }
    }
  }
}
