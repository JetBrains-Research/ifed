import kotlinx.coroutines.async
import kotlinx.coroutines.channels.ClosedReceiveChannelException
import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.sandbox.ExecuteRequest
import org.jetbrains.ifed.sandbox.ExecuteResponse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Duration
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SandboxWorkerPoolTest {

  private suspend fun <T> withPool(pool: WorkerPool, block: suspend () -> T): T = pool.use {
    it.start()
    block()
  }

  @Test
  fun postWithColdStart(@TempDir tempDir: Path) = runTest {
    val factory = TestInProcessWorkerRuntimeFactory(tempDir)
    val config = SandboxWorkerPoolConfig(poolSize = 1, idleTimeout = Duration.ofSeconds(1))
    val pool = WorkerPool(config, factory)
    withPool(pool) {
      val response = pool.post(ExecuteRequest.getDefaultInstance())
      assertEquals(ExecuteResponse.getDefaultInstance(), response)
    }
  }

  @Test
  fun postWithWarmWorker(@TempDir tempDir: Path) = runTest {
    val factory = TestInProcessWorkerRuntimeFactory(tempDir)
    val config = SandboxWorkerPoolConfig(poolSize = 1, idleTimeout = Duration.ofSeconds(1))
    val pool = WorkerPool(config, factory)
    withPool(pool) {
      pool.post(ExecuteRequest.getDefaultInstance())
      val response = pool.post(ExecuteRequest.getDefaultInstance())
      assertEquals(ExecuteResponse.getDefaultInstance(), response)
    }
  }

  @Test
  fun multipleSequentialPost(@TempDir tempDir: Path) = runTest {
    val factory = TestInProcessWorkerRuntimeFactory(tempDir)
    val config = SandboxWorkerPoolConfig(poolSize = 2, idleTimeout = Duration.ofSeconds(1))
    val pool = WorkerPool(config, factory)
    withPool(pool) {
      repeat(5) {
        val response = pool.post(ExecuteRequest.getDefaultInstance())
        assertEquals(ExecuteResponse.getDefaultInstance(), response)
      }
    }
  }

  @Test
  fun concurrentPost(@TempDir tempDir: Path) = runTest {
    val factory = TestInProcessWorkerRuntimeFactory(tempDir)
    val config = SandboxWorkerPoolConfig(poolSize = 4, idleTimeout = Duration.ofSeconds(1))
    val pool = WorkerPool(config, factory)
    withPool(pool) {
      val requests = List(8) {
        async { pool.post(ExecuteRequest.getDefaultInstance()) }
      }
      requests.forEach { deferred ->
        assertEquals(ExecuteResponse.getDefaultInstance(), deferred.await())
      }
    }
  }

  @Test
  fun workerNotAlive(@TempDir tempDir: Path) = runTest {
    val factory = TestInProcessWorkerRuntimeFactory(tempDir)
    val config = SandboxWorkerPoolConfig(poolSize = 2, idleTimeout = Duration.ofSeconds(1))
    val pool = WorkerPool(config, factory)
    withPool(pool) {
      pool.post(ExecuteRequest.getDefaultInstance())
      pool.post(ExecuteRequest.getDefaultInstance())
      factory.runtimes.first().stop()
      val response = pool.post(ExecuteRequest.getDefaultInstance())
      assertEquals(ExecuteResponse.getDefaultInstance(), response)
    }
  }

  @Test
  fun close(@TempDir tempDir: Path) = runTest {
    val factory = TestInProcessWorkerRuntimeFactory(tempDir)
    val config = SandboxWorkerPoolConfig(poolSize = 1, idleTimeout = Duration.ofSeconds(1))
    val pool = WorkerPool(config, factory)
    pool.start()
    pool.post(ExecuteRequest.getDefaultInstance())
    pool.close()
  }

  @Test
  fun postAfterClose() = runTest {
    val factory = FailingStartRuntimeFactory()
    val config = SandboxWorkerPoolConfig(poolSize = 1, idleTimeout = Duration.ofSeconds(1))
    val pool = WorkerPool(config, factory)
    pool.start()
    pool.close()
    assertThrows<ClosedReceiveChannelException> {
      pool.post(ExecuteRequest.getDefaultInstance())
    }
  }

  @Test
  fun stoppedWorkerRunThrows() = runTest {
    val factory = FailingStartRuntimeFactory()
    val config = SandboxWorkerPoolConfig(poolSize = 1, idleTimeout = Duration.ofSeconds(1))
    val pool = WorkerPool(config, factory)
    withPool(pool) {
      val thrown = assertThrows<RuntimeException> {
        pool.post(ExecuteRequest.getDefaultInstance())
      }
      assertTrue(thrown.message!!.contains("start failed"))
    }
  }

  @Test
  fun workerExecuteThrows(@TempDir tempDir: Path) = runTest {
    val factory = ThrowingExecuteWorkerRuntimeFactory(tempDir)
    val config = SandboxWorkerPoolConfig(poolSize = 1, idleTimeout = Duration.ofSeconds(1))
    val pool = WorkerPool(config, factory)
    withPool(pool) {
      assertThrows<Exception> {
        pool.post(ExecuteRequest.getDefaultInstance())
      }
    }
  }

  @Test
  fun workerRecoveryAfterExecuteThrows(@TempDir tempDir: Path) = runTest {
    val factory = TestInProcessWorkerRuntimeFactory(tempDir)
    val config = SandboxWorkerPoolConfig(poolSize = 1, idleTimeout = Duration.ofSeconds(10))
    val pool = WorkerPool(config, factory)
    withPool(pool) {
      // First call succeeds and warms up the worker
      pool.post(ExecuteRequest.getDefaultInstance())

      // Stop the worker's server to simulate failure
      factory.runtimes.first().stop()

      // Next call should detect dead worker, restart it, and succeed
      val response = pool.post(ExecuteRequest.getDefaultInstance())
      assertEquals(ExecuteResponse.getDefaultInstance(), response)
    }
  }

  @Test
  fun idleTimeoutEvictsWorker(@TempDir tempDir: Path) = runTest {
    val factory = TestInProcessWorkerRuntimeFactory(tempDir)
    val idleTimeout = Duration.ofMillis(100)
    val config = SandboxWorkerPoolConfig(poolSize = 1, idleTimeout = idleTimeout)
    val pool = WorkerPool(config, factory)
    withPool(pool) {
      // Warm up worker
      pool.post(ExecuteRequest.getDefaultInstance())
      val firstRuntime = factory.runtimes.first()
      assertTrue(firstRuntime.alive())

      // Wait for idle timeout + multiple stopper intervals to ensure eviction
      // Use Thread.sleep for real time since pool runs on separate scope
      Thread.sleep(idleTimeout.toMillis() * 3)

      // Worker should have been stopped
      assertFalse(firstRuntime.alive())

      // Pool should still work by starting a new worker
      val response = pool.post(ExecuteRequest.getDefaultInstance())
      assertEquals(ExecuteResponse.getDefaultInstance(), response)
    }
  }

  @Test
  fun postBeforeStart() = runTest {
    val factory = FailingStartRuntimeFactory()
    val config = SandboxWorkerPoolConfig(poolSize = 1, idleTimeout = Duration.ofSeconds(1))
    val pool = WorkerPool(config, factory)
    assertThrows<IllegalStateException> {
      pool.post(ExecuteRequest.getDefaultInstance())
    }
  }

  @Test
  fun doubleStartIsIdempotent(@TempDir tempDir: Path) = runTest {
    val factory = TestInProcessWorkerRuntimeFactory(tempDir)
    val config = SandboxWorkerPoolConfig(poolSize = 1, idleTimeout = Duration.ofSeconds(1))
    val pool = WorkerPool(config, factory)
    pool.use {
      it.start()
      it.start() // Should not throw, just warn
      assertEquals(1, factory.runtimes.size)
    }
  }

  @Test
  fun neverStartedRuntimeIsAlive(@TempDir tempDir: Path) = runTest {
    val factory = TestInProcessWorkerRuntimeFactory(tempDir)
    val runtime = factory.create()

    // Fresh runtime should not be considered alive (like SpawnedWorkerRuntime)
    assertFalse(runtime.alive(), "Never-started runtime should not be alive")

    // Calling stop on never-started runtime should be safe
    runtime.stop()
  }
}
