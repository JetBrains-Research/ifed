import kotlinx.coroutines.async
import kotlinx.coroutines.channels.ClosedReceiveChannelException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.sandbox.ExecuteRequest
import org.jetbrains.ifed.sandbox.ExecuteResponse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Duration
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class SandboxWorkerPoolTest {

  @Test
  fun startInitializesPool(@TempDir tempDir: Path): Unit = runBlocking {
    val factory = TestInProcessWorkerRuntimeFactory(tempDir)
    val config = SandboxWorkerPoolConfig(poolSize = 1, idleTimeout = Duration.ofSeconds(1))
    val pool = SandboxWorkerPool(config, factory)
    try {
      pool.start()
      val response = pool.post(ExecuteRequest.getDefaultInstance())
      assertNotNull(response)
    } finally {
      Thread {
        try {
          pool.close()
        } catch (_: Exception) {
        }
      }.apply { isDaemon = true; start() }
    }
  }

  @Test
  fun postWithColdStart(@TempDir tempDir: Path) = runTest {
    val factory = TestInProcessWorkerRuntimeFactory(tempDir)
    val config = SandboxWorkerPoolConfig(poolSize = 1, idleTimeout = Duration.ofSeconds(1))
    val pool = SandboxWorkerPool(config, factory)
    try {
      pool.start()
      val response = pool.post(ExecuteRequest.getDefaultInstance())
      assertEquals(ExecuteResponse.getDefaultInstance(), response)
    } finally {
      Thread {
        try {
          pool.close()
        } catch (_: Exception) {
        }
      }.apply { isDaemon = true; start() }
    }
  }

  @Test
  fun postWithWarmWorker(@TempDir tempDir: Path) = runTest {
    val factory = TestInProcessWorkerRuntimeFactory(tempDir)
    val config = SandboxWorkerPoolConfig(poolSize = 1, idleTimeout = Duration.ofSeconds(1))
    val pool = SandboxWorkerPool(config, factory)
    try {
      pool.start()
      pool.post(ExecuteRequest.getDefaultInstance())
      val response = pool.post(ExecuteRequest.getDefaultInstance())
      assertEquals(ExecuteResponse.getDefaultInstance(), response)
    } finally {
      Thread {
        try {
          pool.close()
        } catch (_: Exception) {
        }
      }.apply { isDaemon = true; start() }
    }
  }

  @Test
  fun multipleSequentialPost(@TempDir tempDir: Path) = runTest {
    val factory = TestInProcessWorkerRuntimeFactory(tempDir)
    val config = SandboxWorkerPoolConfig(poolSize = 2, idleTimeout = Duration.ofSeconds(1))
    val pool = SandboxWorkerPool(config, factory)
    try {
      pool.start()
      repeat(5) {
        val response = pool.post(ExecuteRequest.getDefaultInstance())
        assertEquals(ExecuteResponse.getDefaultInstance(), response)
      }
    } finally {
      Thread {
        try {
          pool.close()
        } catch (_: Exception) {
        }
      }.apply { isDaemon = true; start() }
    }
  }

  @Test
  fun concurrentPost(@TempDir tempDir: Path) = runTest {
    val factory = TestInProcessWorkerRuntimeFactory(tempDir)
    val config = SandboxWorkerPoolConfig(poolSize = 4, idleTimeout = Duration.ofSeconds(1))
    val pool = SandboxWorkerPool(config, factory)
    try {
      pool.start()
      val requests = List(8) {
        async { pool.post(ExecuteRequest.getDefaultInstance()) }
      }
      requests.forEach { deferred ->
        assertEquals(ExecuteResponse.getDefaultInstance(), deferred.await())
      }
    } finally {
      Thread {
        try {
          pool.close()
        } catch (_: Exception) {
        }
      }.apply { isDaemon = true; start() }
    }
  }

  @Test
  fun workerNotAlive(@TempDir tempDir: Path) = runTest {
    val factory = TestInProcessWorkerRuntimeFactory(tempDir)
    val config = SandboxWorkerPoolConfig(poolSize = 2, idleTimeout = Duration.ofSeconds(1))
    val pool = SandboxWorkerPool(config, factory)
    try {
      pool.start()
      pool.post(ExecuteRequest.getDefaultInstance())
      pool.post(ExecuteRequest.getDefaultInstance())
      factory.runtimes.first().stop()
      val response = pool.post(ExecuteRequest.getDefaultInstance())
      assertEquals(ExecuteResponse.getDefaultInstance(), response)
    } finally {
      Thread {
        try {
          pool.close()
        } catch (_: Exception) {
        }
      }.apply { isDaemon = true; start() }
    }
  }

  @Test
  fun close(@TempDir tempDir: Path) = runTest {
    val factory = TestInProcessWorkerRuntimeFactory(tempDir)
    val config = SandboxWorkerPoolConfig(poolSize = 1, idleTimeout = Duration.ofSeconds(1))
    val pool = SandboxWorkerPool(config, factory)
    pool.start()
    pool.post(ExecuteRequest.getDefaultInstance())
    Thread {
      try {
        pool.close()
      } catch (_: Exception) {
      }
    }.apply { isDaemon = true; start() }
  }

  @Test
  fun postAfterClose() = runBlocking {
    val factory = FailingStartRuntimeFactory()
    val config = SandboxWorkerPoolConfig(poolSize = 1, idleTimeout = Duration.ofSeconds(1))
    val pool = SandboxWorkerPool(config, factory)
    pool.start()
    pool.close()
    assertThrows<ClosedReceiveChannelException> {
      kotlinx.coroutines.runBlocking {
        pool.post(ExecuteRequest.getDefaultInstance())
      }
    }
  }

  @Test
  fun stoppedWorkerRunThrows() = runTest {
    val factory = FailingStartRuntimeFactory()
    val config = SandboxWorkerPoolConfig(poolSize = 1, idleTimeout = Duration.ofSeconds(1))
    val pool = SandboxWorkerPool(config, factory)
    pool.start()
    val thrown = assertThrows<RuntimeException> {
      kotlinx.coroutines.runBlocking {
        pool.post(ExecuteRequest.getDefaultInstance())
      }
    }
    assertTrue(thrown.message!!.contains("start failed"))
  }

  @Test
  fun workerExecuteThrows(@TempDir tempDir: Path) = runTest {
    val factory = ThrowingExecuteWorkerRuntimeFactory(tempDir)
    val config = SandboxWorkerPoolConfig(poolSize = 1, idleTimeout = Duration.ofSeconds(1))
    val pool = SandboxWorkerPool(config, factory)
    pool.start()
    assertThrows<Exception> {
      kotlinx.coroutines.runBlocking {
        pool.post(ExecuteRequest.getDefaultInstance())
      }
    }
    Thread {
      try {
        pool.close()
      } catch (_: Exception) {
      }
    }.apply { isDaemon = true; start() }
  }
}
