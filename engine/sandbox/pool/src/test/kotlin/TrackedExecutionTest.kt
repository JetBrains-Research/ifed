package org.jetbrains.ifed.engine.sandbox.pool

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.toList
import org.jetbrains.ifed.engine.api.common.*
import org.jetbrains.ifed.engine.sandbox.api.*
import org.jetbrains.ifed.engine.sandbox.isolation.api.ProcessIsolation
import org.jetbrains.ifed.engine.sandbox.isolation.api.ProcessIsolationFactory
import org.jetbrains.ifed.engine.sandbox.worker.AbstractEngineService
import org.jetbrains.ifed.engine.sandbox.worker.CoreWorkerRuntime
import org.jetbrains.ifed.sandbox.CommandType
import org.jetbrains.ifed.sandbox.ExecuteRequest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import kotlin.test.*

private class TrackedCommand : WorkerCommand {
  override fun makeRequest(inputDir: Path, outputDir: Path): ExecuteRequest =
    ExecuteRequest.newBuilder().setCommandType(CommandType.CT_FEDERATE).build()
  override fun done() {}
}

object TrackedCrashWorker {
  @JvmStatic
  fun main(args: Array<String>) = runBlocking {
    val options = args.toList().chunked(2).associate { it[0] to it[1] }
    val service = object : AbstractEngineService() {
      override suspend fun handle(request: ExecuteRequest): ByteArray {
        ExecutionProgress.report(ExecutionStage.SOURCE_PREPARATION)
        delay(300)
        Runtime.getRuntime().halt(137)
        return byteArrayOf()
      }
    }
    CoreWorkerRuntime(Path.of(options.getValue("--socket")), options.getValue("--id"), service).use {
      it.start()
      Files.createFile(Path.of(options.getValue("--ready")))
      it.wait()
    }
  }
}

class TrackedExecutionTest {
  @Test
  fun `successful execution warnings cross sandbox and do not leak`(@TempDir dir: Path) = runBlocking {
    val warning = ExecutionWarning(WarningReason.MPS_PRECISION_REDUCED, ExecutionStage.TRAINING,
      DiagnosticField(DiagnosticSubject.MODEL_PARAMETER, null, "weight"))
    var calls = 0
    val service = object : AbstractEngineService() {
      override suspend fun handle(request: ExecuteRequest): ByteArray = withContext(Dispatchers.IO) {
        calls++
        if (calls <= 2) ExecutionWarnings.report(warning)
        if (calls == 2) error("private failure")
        byteArrayOf(42)
      }
    }
    withPool(dir, service) { pool ->
      repeat(3) { index ->
        val collector = WarningCollector()
        withContext(ExecutionWarnings.context(collector)) {
          if (index == 1) assertFailsWith<ExecutionFailure> { pool.post(TrackedCommand(), affinityKey = "") }
          else assertContentEquals(byteArrayOf(42), pool.post(TrackedCommand(), affinityKey = ""))
        }
        assertEquals(if (index == 0) listOf(warning) else emptyList(), collector.snapshot())
      }
    }
  }

  @Test
  fun `typed failure survives dispatch and never includes private exception data`(@TempDir dir: Path) = runBlocking {
    val context = FailureContext(SourceLocation("plan.py", "source", 42), listOf(FieldObservation(
      DiagnosticField(DiagnosticSubject.SOURCE_OUTPUT, null, "x"), null, TensorDescription(DiagnosticType.FLOAT32, listOf(123, 4)))))
    val service = object : AbstractEngineService() {
      override suspend fun handle(request: ExecuteRequest): ByteArray = withContext(Dispatchers.IO) {
        ExecutionProgress.report(ExecutionStage.SOURCE_PREPARATION)
        throw ExecutionFailure(FailureReason.SOURCE_ROW_COUNT_MISMATCH, ExecutionStage.SOURCE_PREPARATION,
          IllegalArgumentException("PRIVATE_SENTINEL /private/dataset?token=secret"), context)
      }
    }
    val events = service.executeTracked(ExecuteRequest.getDefaultInstance()).toList()
    assertEquals(ExecutionStage.SOURCE_PREPARATION.name, events[events.lastIndex - 1].stage)
    assertEquals("", events.last().result.error)
    assertFalse(events.toString().contains("PRIVATE_SENTINEL"))
    withPool(dir, service) { pool ->
      val error = assertFailsWith<ExecutionFailure> { pool.post(TrackedCommand(), affinityKey = "") }
      assertEquals(FailureReason.SOURCE_ROW_COUNT_MISMATCH, error.reason)
      assertEquals(ExecutionStage.SOURCE_PREPARATION, error.stage)
      assertNull(error.cause)
      assertEquals(context, error.context)
    }
  }

  @Test
  fun `arbitrary messages cannot claim a native reason or OOM`(@TempDir dir: Path) = runBlocking {
    val service = object : AbstractEngineService() {
      override suspend fun handle(request: ExecuteRequest): ByteArray {
        ExecutionProgress.report(ExecutionStage.TRAINING)
        error("WORKER_OOM_KILLED SOURCE_ROW_COUNT_MISMATCH PRIVATE_SENTINEL")
      }
    }
    withPool(dir, service) { pool ->
      val error = assertFailsWith<ExecutionFailure> { pool.post(TrackedCommand(), affinityKey = "") }
      assertEquals(FailureReason.UNKNOWN, error.reason)
      assertEquals(ExecutionStage.TRAINING, error.stage)
      assertFalse(error.toString().contains("PRIVATE_SENTINEL"))
    }
  }

  @Test
  fun `deadline retains the observed stage and the pool recovers`(@TempDir dir: Path) = runBlocking {
    var calls = 0
    val service = object : AbstractEngineService() {
      override suspend fun handle(request: ExecuteRequest): ByteArray {
        if (++calls == 1) {
          ExecutionProgress.report(ExecutionStage.TRAINING)
          awaitCancellation()
        }
        return byteArrayOf(42)
      }
    }
    withPool(dir, service, Duration.ofMillis(500)) { pool ->
      val error = assertFailsWith<ExecutionFailure> { pool.post(TrackedCommand(), affinityKey = "") }
      assertEquals(FailureReason.EXECUTION_DEADLINE_EXCEEDED, error.reason)
      assertEquals(ExecutionStage.TRAINING, error.stage)
      assertContentEquals(byteArrayOf(42), pool.post(TrackedCommand(), affinityKey = ""))
    }
  }

  @Test
  fun `cancellation is propagated without a failure response`() = runBlocking {
    val service = object : AbstractEngineService() {
      override suspend fun handle(request: ExecuteRequest): ByteArray = throw CancellationException("PRIVATE_SENTINEL")
    }
    assertFailsWith<CancellationException> { service.executeTracked(ExecuteRequest.getDefaultInstance()).toList() }
    Unit
  }

  @Test
  fun `allocation failure recycles worker and next call starts with a fresh stage`(@TempDir dir: Path) = runBlocking {
    var calls = 0
    val service = object : AbstractEngineService() {
      override suspend fun handle(request: ExecuteRequest): ByteArray {
        when (++calls) {
          1 -> {
            ExecutionProgress.report(ExecutionStage.DATASET_LOADING)
            throw OutOfMemoryError("PRIVATE_SENTINEL")
          }
          2 -> error("PRIVATE_SENTINEL")
        }
        return byteArrayOf(42)
      }
    }
    withPool(dir, service) { pool ->
      val allocation = assertFailsWith<ExecutionFailure> { pool.post(TrackedCommand(), affinityKey = "") }
      assertEquals(FailureReason.ALLOCATION_FAILED, allocation.reason)
      assertEquals(ExecutionStage.DATASET_LOADING, allocation.stage)
      val unknown = assertFailsWith<ExecutionFailure> { pool.post(TrackedCommand(), affinityKey = "") }
      assertEquals(FailureReason.UNKNOWN, unknown.reason)
      assertEquals(ExecutionStage.STARTING, unknown.stage)
      assertContentEquals(byteArrayOf(42), pool.post(TrackedCommand(), affinityKey = ""))
    }
  }

  @Test
  @Tag("sandbox")
  fun `exit 137 without OOM evidence preserves stage and does not claim OOM`(@TempDir dir: Path) = runBlocking {
    val isolation = object : ProcessIsolationFactory {
      override fun create(workerId: String) = object : ProcessIsolation {
        override fun setup() {}
        override fun close() {}
        override fun java(args: List<String>): List<String> = listOf(
          Path.of(System.getProperty("java.home"), "bin/java").toString(),
          "-Xmx128m", "-cp", System.getProperty("java.class.path"), TrackedCrashWorker::class.java.name,
        ) + args.drop(args.indexOf("--socket"))
      }
    }
    val jar = Files.createFile(dir.resolve("unused.jar"))
    val factory = object : WorkerRuntimeFactory {
      override fun create() = ProcessWorkerRuntime(ProcessWorkerRuntimeConfig(), jar, isolation)
    }
    WorkerPool(WorkerPoolConfig(1, Duration.ofMinutes(1)), factory).use { pool ->
      pool.start()
      repeat(2) {
        val error = assertFailsWith<ExecutionFailure> { pool.post(TrackedCommand(), affinityKey = "") }
        assertTrue(error.reason in setOf(FailureReason.WORKER_EXIT_UNKNOWN, FailureReason.WORKER_CONNECTION_LOST))
        assertEquals(ExecutionStage.SOURCE_PREPARATION, error.stage)
      }
    }
  }

  private suspend fun withPool(
    dir: Path,
    service: AbstractEngineService,
    timeout: Duration = Duration.ofSeconds(10),
    block: suspend (WorkerPool) -> Unit,
  ) {
    val factory = object : WorkerRuntimeFactory {
      override fun create() = CoreWorkerRuntime(dir.resolve("worker.sock"), "tracked", service)
    }
    WorkerPool(WorkerPoolConfig(1, Duration.ofMinutes(1), executionTimeout = timeout), factory).use {
      it.start()
      block(it)
    }
  }
}
