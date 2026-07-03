package org.jetbrains.ifed.engine.sandbox.pool

import kotlinx.coroutines.*
import kotlinx.coroutines.channels.ClosedReceiveChannelException
import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.engine.api.server.NoopTaskEnvironment
import org.jetbrains.ifed.engine.sandbox.api.WorkerRuntime
import org.jetbrains.ifed.engine.sandbox.api.WorkerRuntimeFactory
import org.jetbrains.ifed.engine.sandbox.common.WorkerPaths
import org.jetbrains.ifed.engine.sandbox.worker.CoreWorkerRuntime
import org.jetbrains.ifed.sandbox.ExecuteRequest
import org.jetbrains.ifed.sandbox.ExecuteResponse
import org.jetbrains.ifed.sandbox.SandboxEngineGrpcKt
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TestCommand : WorkerCommand {
  override fun makeRequest(inputDir: Path, outputDir: Path): ExecuteRequest = ExecuteRequest.getDefaultInstance()
  override fun done() {}
}

class FailingMakeRequestCommand : WorkerCommand {
  override fun makeRequest(inputDir: Path, outputDir: Path): ExecuteRequest {
    throw RuntimeException("makeRequest failed")
  }

  override fun done() {}
}

class SandboxWorkerPoolTest {

  private suspend fun <T> withPool(pool: WorkerPool, block: suspend () -> T): T = pool.use {
    it.start()
    block()
  }

  @Test
  fun postColdStartAndWarmReuse(@TempDir tempDir: Path) = runTest {
    val factory = TestCoreWorkerRuntimeFactory(tempDir)
    val config = WorkerPoolConfig(workerCount = 1, idleTimeout = Duration.ofSeconds(1))
    val pool = WorkerPool(config, factory)
    withPool(pool) {
      pool.post(TestCommand(), affinityKey = "")
      // Verify worker was created
      assertEquals(1, factory.runtimes.size)
      val firstWorker = factory.runtimes.first()

      // Second post should reuse the warm worker
      pool.post(TestCommand(), affinityKey = "")
      // No new worker should be created
      assertEquals(1, factory.runtimes.size)
      assertTrue(firstWorker.alive())
    }
  }

  @Test
  fun multipleSequentialPost(@TempDir tempDir: Path) = runTest {
    val factory = TestCoreWorkerRuntimeFactory(tempDir)
    val config = WorkerPoolConfig(workerCount = 2, idleTimeout = Duration.ofSeconds(1))
    val pool = WorkerPool(config, factory)
    withPool(pool) {
      repeat(5) {
        pool.post(TestCommand(), affinityKey = "")
      }
    }
  }

  @Test
  fun concurrentPost(@TempDir tempDir: Path) = runTest {
    val factory = TestCoreWorkerRuntimeFactory(tempDir)
    val config = WorkerPoolConfig(workerCount = 4, idleTimeout = Duration.ofSeconds(1))
    val pool = WorkerPool(config, factory)
    withPool(pool) {
      val requests = List(8) {
        async { pool.post(TestCommand(), affinityKey = "") }
      }
      requests.forEach { it.await() }
    }
  }

  @Test
  fun workerNotAlive(@TempDir tempDir: Path) = runTest {
    val factory = TestCoreWorkerRuntimeFactory(tempDir)
    val config = WorkerPoolConfig(workerCount = 2, idleTimeout = Duration.ofSeconds(1))
    val pool = WorkerPool(config, factory)
    withPool(pool) {
      pool.post(TestCommand(), affinityKey = "")
      pool.post(TestCommand(), affinityKey = "")
      factory.runtimes.first().stop()
      pool.post(TestCommand(), affinityKey = "")
    }
  }

  @Test
  fun postAfterClose(@TempDir tempDir: Path) = runTest {
    val factory = TestCoreWorkerRuntimeFactory(tempDir)
    val config = WorkerPoolConfig(workerCount = 1, idleTimeout = Duration.ofSeconds(1))
    val pool = WorkerPool(config, factory)
    pool.start()
    pool.close()
    assertThrows<ClosedReceiveChannelException> {
      pool.post(TestCommand(), affinityKey = "")
    }
  }

  @Test
  fun stoppedWorkerRunThrows(@TempDir tempDir: Path) = runTest {
    val factory = FailingStartRuntimeFactory()
    val config = WorkerPoolConfig(workerCount = 1, idleTimeout = Duration.ofSeconds(1))
    val pool = WorkerPool(config, factory)
    withPool(pool) {
      val thrown = assertThrows<RuntimeException> {
        pool.post(TestCommand(), affinityKey = "")
      }
      assertTrue(thrown.message!!.contains("start failed"))
    }
  }

  @Test
  fun workerExecuteThrows(@TempDir tempDir: Path) = runTest {
    val factory = ThrowingExecuteWorkerRuntimeFactory(tempDir)
    val config = WorkerPoolConfig(workerCount = 1, idleTimeout = Duration.ofSeconds(1))
    val pool = WorkerPool(config, factory)
    withPool(pool) {
      assertThrows<Exception> {
        pool.post(TestCommand(), affinityKey = "")
      }
    }
  }

  @Test
  fun commandMakeRequestThrows(@TempDir tempDir: Path) = runTest {
    val factory = TestCoreWorkerRuntimeFactory(tempDir)
    val config = WorkerPoolConfig(workerCount = 1, idleTimeout = Duration.ofSeconds(1))
    val pool = WorkerPool(config, factory)
    withPool(pool) {
      val thrown = assertThrows<RuntimeException> {
        pool.post(FailingMakeRequestCommand(), affinityKey = "")
      }
      assertTrue(thrown.message!!.contains("makeRequest failed"))
      // Worker should be returned to pool and still be available
      pool.post(TestCommand(), affinityKey = "")
    }
  }

  @Test
  fun responseWithError(@TempDir tempDir: Path) = runTest {
    val factory = ErrorResponseWorkerRuntimeFactory(tempDir)
    val config = WorkerPoolConfig(workerCount = 1, idleTimeout = Duration.ofSeconds(1))
    val pool = WorkerPool(config, factory)
    withPool(pool) {
      val thrown = assertThrows<RuntimeException> {
        pool.post(TestCommand(), affinityKey = "")
      }
      assertTrue(thrown.message!!.contains("Worker execution failed: execution error"))
    }
  }

  @Test
  fun retryExhaustion(@TempDir tempDir: Path) = runTest {
    val factory = AlwaysDeadRuntimeFactory()
    val config = WorkerPoolConfig(workerCount = 2, idleTimeout = Duration.ofSeconds(1))
    val pool = WorkerPool(config, factory)
    withPool(pool) {
      val thrown = assertThrows<IllegalStateException> {
        pool.post(TestCommand(), affinityKey = "")
      }
      assertTrue(thrown.message!!.contains("All workers are dead, giving up after"))
    }
  }

  @Test
  fun workerRecoveryAfterExecuteThrows(@TempDir tempDir: Path) = runTest {
    val factory = TestCoreWorkerRuntimeFactory(tempDir)
    val config = WorkerPoolConfig(workerCount = 1, idleTimeout = Duration.ofSeconds(10))
    val pool = WorkerPool(config, factory)
    withPool(pool) {
      // First call succeeds and warms up the worker
      pool.post(TestCommand(), affinityKey = "")

      // Stop the worker's server to simulate failure
      factory.runtimes.first().stop()

      // Next call should detect dead worker, restart it, and succeed
      pool.post(TestCommand(), affinityKey = "")
    }
  }

  @Test
  fun idleTimeoutEvictsWorker(@TempDir tempDir: Path) = runTest {
    val factory = TestCoreWorkerRuntimeFactory(tempDir)
    val idleTimeout = Duration.ofMillis(100)
    val config = WorkerPoolConfig(workerCount = 1, idleTimeout = idleTimeout)
    val pool = WorkerPool(config, factory)
    withPool(pool) {
      // Warm up worker
      pool.post(TestCommand(), affinityKey = "")
      val firstRuntime = factory.runtimes.first()
      assertTrue(firstRuntime.alive())

      // Wait for idle timeout + multiple stopper intervals to ensure eviction
      // Use Thread.sleep for real time since pool runs on separate scope
      Thread.sleep(idleTimeout.toMillis() * 3)

      // Worker should have been stopped
      assertFalse(firstRuntime.alive())

      // Pool should still work by starting a new worker
      pool.post(TestCommand(), affinityKey = "")
    }
  }

  @Test
  fun postBeforeStart(@TempDir tempDir: Path) = runTest {
    val factory = FailingStartRuntimeFactory()
    val config = WorkerPoolConfig(workerCount = 1, idleTimeout = Duration.ofSeconds(1))
    val pool = WorkerPool(config, factory)
    assertThrows<IllegalStateException> {
      pool.post(TestCommand(), affinityKey = "")
    }
  }

  @Test
  fun cleansUpWorkerDirectoriesAfterExecution(@TempDir tempDir: Path) = runTest {
    val factory = TestCoreWorkerRuntimeFactory(tempDir)
    val config = WorkerPoolConfig(workerCount = 1, idleTimeout = Duration.ofSeconds(1))
    val pool = WorkerPool(config, factory)

    var capturedInputDir: Path? = null
    var capturedOutputDir: Path? = null
    val command = object : WorkerCommand {
      override fun makeRequest(inputDir: Path, outputDir: Path): ExecuteRequest {
        capturedInputDir = inputDir
        capturedOutputDir = outputDir
        Files.createDirectories(inputDir)
        Files.createDirectories(outputDir)
        Files.writeString(inputDir.resolve("input.txt"), "data")
        Files.writeString(outputDir.resolve("output.txt"), "data")
        return ExecuteRequest.getDefaultInstance()
      }
      override fun done() {}
    }

    val workerId = try {
      withPool(pool) {
        pool.post(command, affinityKey = "")
        factory.runtimes.first().workerId
      }
    } finally {
      WorkerPaths(factory.runtimes.first().workerId).delete()
    }

    val paths = WorkerPaths(workerId)
    assertTrue(capturedInputDir!!.toFile().list().isNullOrEmpty())
    assertTrue(capturedOutputDir!!.toFile().list().isNullOrEmpty())
  }

  @Test
  fun cleanupPreservesSocketAndLibDirs(@TempDir tempDir: Path) {
    val paths = WorkerPaths("cleanup-test")
    try {
      paths.create()
      Files.writeString(paths.inputDir.resolve("input.txt"), "data")
      Files.writeString(paths.outputDir.resolve("output.txt"), "data")
      Files.writeString(paths.tmpDir.resolve("tmp.txt"), "data")
      Files.writeString(paths.socketDir.resolve("worker.sock"), "socket")
      Files.writeString(paths.libDir.resolve("worker.jar"), "jar-content")

      paths.cleanup()

      assertTrue(paths.inputDir.toFile().list().isNullOrEmpty())
      assertTrue(paths.outputDir.toFile().list().isNullOrEmpty())
      assertTrue(paths.tmpDir.toFile().list().isNullOrEmpty())
      assertTrue(Files.exists(paths.socketDir.resolve("worker.sock")))
      assertTrue(Files.exists(paths.libDir.resolve("worker.jar")))
    } finally {
      paths.delete()
    }
  }

  @Test
  fun cancellationStopsWorkerAndPoolRecovers(@TempDir tempDir: Path) = runBlocking {
    val executionStarted = CompletableDeferred<Unit>()
    val firstCall = AtomicBoolean(true)
    val service = object : SandboxEngineGrpcKt.SandboxEngineCoroutineImplBase() {
      override suspend fun execute(request: ExecuteRequest): ExecuteResponse {
        if (firstCall.getAndSet(false)) {
          executionStarted.complete(Unit)
          suspendCancellableCoroutine<Unit> { }
        }
        return ExecuteResponse.getDefaultInstance()
      }
    }

    val runtimes = mutableListOf<CoreWorkerRuntime>()
    var counter = 0
    val factory = object : WorkerRuntimeFactory {
      override fun create(): WorkerRuntime {
        counter++
        val socketPath = tempDir.resolve("worker-cancel-$counter.sock")
        val runtime = CoreWorkerRuntime(socketPath, "worker-cancel-$counter", service)
        runtimes.add(runtime)
        return runtime
      }
    }

    val config = WorkerPoolConfig(workerCount = 1, idleTimeout = Duration.ofSeconds(10))
    val pool = WorkerPool(config, factory)
    pool.start()

    try {
      val postJob = launch { pool.post(TestCommand(), affinityKey = "") }
      executionStarted.await()
      postJob.cancel()
      postJob.join()

      assertFalse(runtimes.first().alive())

      pool.post(TestCommand(), affinityKey = "")
      assertTrue(runtimes.first().alive())
    } finally {
      pool.close()
    }
  }

  @Test
  fun doubleStartIsIdempotent(@TempDir tempDir: Path) = runTest {
    val factory = TestCoreWorkerRuntimeFactory(tempDir)
    val config = WorkerPoolConfig(workerCount = 1, idleTimeout = Duration.ofSeconds(1))
    val pool = WorkerPool(config, factory)
    pool.use {
      it.start()
      it.start() // Should not throw, just warn
      assertEquals(0, factory.runtimes.size)
    }
  }

  @Test
  fun crossTaskAcquireRecyclesWorker(@TempDir tempDir: Path) = runTest {
    val factory = CountingWorkerRuntimeFactory(tempDir)
    val config = WorkerPoolConfig(workerCount = 1, idleTimeout = Duration.ofSeconds(10))
    val pool = WorkerPool(config, factory)
    withPool(pool) {
      val env = FakeTaskEnvironment("D")
      pool.post(TestCommand(), env, "taskA")
      assertEquals(1, factory.runtimes.size)
      val r = factory.runtimes.first()
      assertEquals(1, r.startCount)
      assertEquals(0, r.stopCount)

      // Same deps, different task: the process is recycled (fresh interpreter) before reuse.
      pool.post(TestCommand(), env, "taskB")
      assertEquals(1, factory.runtimes.size) // same runtime object, recycled in place
      assertEquals(2, r.startCount)
      assertEquals(1, r.stopCount)

      // Same task again: warm reuse, no recycle.
      pool.post(TestCommand(), env, "taskB")
      assertEquals(2, r.startCount)
      assertEquals(1, r.stopCount)
    }
  }

  @Test
  fun sameTaskAcrossPhasesReusesInPlace(@TempDir tempDir: Path) = runTest {
    val factory = CountingWorkerRuntimeFactory(tempDir)
    val config = WorkerPoolConfig(workerCount = 1, idleTimeout = Duration.ofSeconds(10))
    val pool = WorkerPool(config, factory)
    withPool(pool) {
      val env = FakeTaskEnvironment("D")
      pool.post(TestCommand(), env, "taskA")
      pool.post(TestCommand(), env, "taskA")
      assertEquals(1, factory.runtimes.size)
      val r = factory.runtimes.first()
      assertEquals(1, r.startCount)
      assertEquals(0, r.stopCount)
    }
  }

  @Test
  fun emptyDescriptorCrossTaskRecycles(@TempDir tempDir: Path) = runTest {
    val factory = CountingWorkerRuntimeFactory(tempDir)
    val config = WorkerPoolConfig(workerCount = 1, idleTimeout = Duration.ofSeconds(10))
    val pool = WorkerPool(config, factory)
    withPool(pool) {
      pool.post(TestCommand(), NoopTaskEnvironment, "taskA")
      val r = factory.runtimes.first()
      pool.post(TestCommand(), NoopTaskEnvironment, "taskB")
      assertEquals(1, factory.runtimes.size)
      assertEquals(2, r.startCount)
      assertEquals(1, r.stopCount)
    }
  }

  @Test
  fun emptyDescriptorSameTaskShares(@TempDir tempDir: Path) = runTest {
    val factory = CountingWorkerRuntimeFactory(tempDir)
    val config = WorkerPoolConfig(workerCount = 1, idleTimeout = Duration.ofSeconds(10))
    val pool = WorkerPool(config, factory)
    withPool(pool) {
      pool.post(TestCommand(), NoopTaskEnvironment, "taskA")
      pool.post(TestCommand(), NoopTaskEnvironment, "taskA")
      assertEquals(1, factory.runtimes.size)
      val r = factory.runtimes.first()
      assertEquals(1, r.startCount)
      assertEquals(0, r.stopCount)
    }
  }

  @Test
  fun concurrentCrossTaskAcquireMakesProgress(@TempDir tempDir: Path) = runTest {
    val factory = CountingWorkerRuntimeFactory(tempDir)
    val config = WorkerPoolConfig(workerCount = 1, idleTimeout = Duration.ofSeconds(10))
    val pool = WorkerPool(config, factory)
    withPool(pool) {
      val env = FakeTaskEnvironment("D")
      // One slot, two tasks: whichever runs second must recycle — both must still complete (no deadlock).
      val a = async { pool.post(TestCommand(), env, "taskA") }
      val b = async { pool.post(TestCommand(), env, "taskB") }
      a.await()
      b.await()
      val r = factory.runtimes.first()
      assertEquals(2, r.startCount)
      assertEquals(1, r.stopCount)
    }
  }
}
