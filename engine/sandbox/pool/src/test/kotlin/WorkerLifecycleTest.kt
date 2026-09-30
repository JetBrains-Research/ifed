package org.jetbrains.ifed.engine.sandbox.pool

import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import org.jetbrains.ifed.engine.api.server.TaskEnvironment
import org.jetbrains.ifed.engine.api.server.LaunchConfig
import org.jetbrains.ifed.engine.sandbox.api.*
import org.jetbrains.ifed.engine.sandbox.worker.CoreWorkerRuntime
import org.jetbrains.ifed.sandbox.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.*

class WorkerLifecycleTest {
  @ParameterizedTest
  @CsvSource("startup,false,false", "startup,true,false", "execution,false,false", "execution,true,false", "cancel,false,false", "cancel,true,false",
    "startup,false,true", "startup,true,true", "execution,false,true", "execution,true,true", "cancel,false,true", "cancel,true,true")
  fun `unconfirmed termination retains ownership and capacity`(
    phase: String, survivingChild: Boolean, recoverRequest: Boolean, @TempDir dir: Path,
  ) = runBlocking {
    val cores = mutableListOf<CoreWorkerRuntime>()
    val entered = CompletableDeferred<Unit>()
    val firstExecution = AtomicBoolean(true)
    var failStop = true
    var stops = 0
    val factory = object : WorkerRuntimeFactory {
      override fun create(): WorkerRuntime {
        val index = cores.size
        val core = CoreWorkerRuntime(dir.resolve("$index.sock"), "lifecycle-${UUID.randomUUID()}",
          object : SandboxEngineGrpcKt.SandboxEngineCoroutineImplBase() {
            override suspend fun execute(request: ExecuteRequest): ExecuteResponse {
              if (index == 0 && firstExecution.getAndSet(false)) {
                entered.complete(Unit)
                if (phase == "cancel") awaitCancellation()
                error("original execution failure")
              }
              return ExecuteResponse.getDefaultInstance()
            }
          })
        cores.add(core)
        return object : WorkerRuntime by core {
          override suspend fun start(launch: LaunchConfig): Path {
            val socket = core.start(launch)
            if (index == 0 && phase == "startup") error("original startup failure")
            return socket
          }
          override suspend fun stop() {
            if (index == 0) {
              stops++
              if (survivingChild) core.stop()
              if (failStop) throw IOException("termination unconfirmed")
            }
            core.stop()
          }
        }
      }
    }
    val pool = WorkerPool(WorkerPoolConfig(1, Duration.ofMinutes(10)), factory)
    try {
      pool.start()
      var failure: Throwable? = null
      val first = launch {
        try { pool.post(TestCommand(), affinityKey = "first") }
        catch (error: Throwable) { failure = error }
      }
      if (phase == "cancel") {
        withTimeout(5_000) { entered.await() }
        first.cancel()
      }
      withTimeout(5_000) { first.join() }
      if (phase == "cancel") assertIs<CancellationException>(failure)
      else assertTrue(assertNotNull(failure).message!!.contains("original $phase failure"))
      assertTrue(assertNotNull(failure).suppressed.any { it.message == "termination unconfirmed" })
      assertEquals(!survivingChild, cores.first().alive())
      withTimeout(5_000) {
        assertFailsWith<IOException> { pool.post(TestCommand(), affinityKey = "next") }
      }
      assertEquals(1, cores.size)
      assertEquals(2, stops)
      if (recoverRequest) {
        failStop = false
        withTimeout(5_000) { pool.post(TestCommand(), affinityKey = "recovered") }
        assertEquals(3, stops)
        assertEquals(1, cores.count { it.alive() })
      } else {
        assertFailsWith<IOException> { pool.close() }
        assertEquals(3, stops)
        failStop = false
      }
      pool.close()
      val finalStops = stops
      pool.close()
      assertEquals(finalStops, stops)
      assertTrue(cores.none { it.alive() })
    } finally {
      failStop = false
      pool.close()
      cores.forEach { it.close() }
    }
  }

  @Test
  fun `idle maintenance retries cleanup after confirmed termination`(@TempDir dir: Path) = runBlocking {
    val stops = Channel<Int>(Channel.UNLIMITED)
    var attempts = 0
    val core = CoreWorkerRuntime(dir.resolve("cleanup.sock"), "cleanup-${UUID.randomUUID()}", TestExecuteService())
    val runtime = object : WorkerRuntime by core {
      override suspend fun stop() {
        core.stop()
        attempts++
        stops.send(attempts)
        if (attempts == 1) throw WorkerCleanupException(IOException("temporary cleanup failure"))
      }
    }
    val pool = WorkerPool(WorkerPoolConfig(1, Duration.ofMillis(100)),
      object : WorkerRuntimeFactory { override fun create() = runtime })
    try {
      pool.start()
      pool.post(TestCommand(), affinityKey = "task")
      assertEquals(1, withTimeout(5_000) { stops.receive() })
      assertEquals(2, withTimeout(5_000) { stops.receive() })
      assertFalse(core.alive())
    } finally {
      pool.close()
      core.close()
    }
  }

  @Test
  fun `background cleanup cannot reclaim capacity already used by a replacement`(@TempDir dir: Path) = runBlocking {
    val cleanupFailed = CompletableDeferred<Unit>()
    val cleanupEntered = CompletableDeferred<Unit>()
    val releaseCleanup = CompletableDeferred<Unit>()
    val replacementEntered = CompletableDeferred<Unit>()
    val releaseWork = CompletableDeferred<Unit>()
    val cores = mutableListOf<CoreWorkerRuntime>()
    var firstStarts = 0
    var firstStops = 0
    val factory = object : WorkerRuntimeFactory {
      override fun create(): WorkerRuntime {
        val index = cores.size
        val core = CoreWorkerRuntime(dir.resolve("$index.sock"), "capacity-${UUID.randomUUID()}",
          object : SandboxEngineGrpcKt.SandboxEngineCoroutineImplBase() {
            override suspend fun execute(request: ExecuteRequest): ExecuteResponse {
              if (index == 1) { replacementEntered.complete(Unit); releaseWork.await() }
              return ExecuteResponse.getDefaultInstance()
            }
          })
        cores.add(core)
        return object : WorkerRuntime by core {
          override suspend fun start(launch: LaunchConfig): Path {
            if (index == 0) firstStarts++
            return core.start(launch)
          }
          override suspend fun stop() {
            core.stop()
            if (index == 0) {
              if (++firstStops == 1) {
                cleanupFailed.complete(Unit)
                throw WorkerCleanupException(IOException("cleanup failed after termination"))
              }
              cleanupEntered.complete(Unit)
              releaseCleanup.await()
            }
          }
        }
      }
    }
    val pool = WorkerPool(WorkerPoolConfig(1, Duration.ofMillis(100)), factory)
    try {
      pool.start()
      pool.post(TestCommand(), affinityKey = "first")
      withTimeout(5_000) { cleanupFailed.await() }
      val replacement = async { pool.post(TestCommand(), affinityKey = "replacement") }
      withTimeout(5_000) { replacementEntered.await(); cleanupEntered.await() }
      val queued = async(start = CoroutineStart.UNDISPATCHED) { pool.post(TestCommand(), affinityKey = "replacement") }
      releaseCleanup.complete(Unit)
      assertNull(withTimeoutOrNull(300) { queued.await() })
      assertEquals(1, firstStarts)
      releaseWork.complete(Unit)
      withTimeout(5_000) { replacement.await(); queued.await() }
      assertEquals(1, firstStarts)
      assertEquals(2, cores.size)
    } finally {
      releaseCleanup.complete(Unit)
      releaseWork.complete(Unit)
      pool.close()
      cores.forEach { it.close() }
    }
  }

  @Test
  fun `shutdown drain deadline includes idle cleanup`(@TempDir dir: Path) = runBlocking {
    val entered = CompletableDeferred<Unit>()
    val release = CompletableDeferred<Unit>()
    val finished = CompletableDeferred<Unit>()
    val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    val core = CoreWorkerRuntime(dir.resolve("drain.sock"), "drain-${UUID.randomUUID()}", TestExecuteService())
    var attempts = 0
    val runtime = object : WorkerRuntime by core {
      override suspend fun stop() = withContext(NonCancellable) {
        attempts++
        entered.complete(Unit)
        release.await()
        core.stop()
        finished.complete(Unit)
        Unit
      }
    }
    val pool = WorkerPool(WorkerPoolConfig(1, Duration.ofMillis(100)),
      object : WorkerRuntimeFactory { override fun create() = runtime }, scope)
    try {
      pool.start()
      pool.post(TestCommand(), affinityKey = "task")
      withTimeout(5_000) { entered.await() }
      withTimeout(40_000) { withContext(Dispatchers.IO) { pool.close() } }
      assertFalse(scope.isActive)
      assertTrue(core.alive())
      release.complete(Unit)
      withTimeout(5_000) { finished.await() }
      pool.close()
      assertFalse(core.alive())
      assertEquals(1, attempts)
    } finally {
      release.complete(Unit)
      pool.close()
      core.close()
    }
  }

  @Test
  fun `partial environment installation retains failed cleanup without consuming capacity`(@TempDir dir: Path) = runBlocking {
    val marker = dir.resolve("installed")
    val original = IllegalArgumentException("install failure")
    var failCleanup = true
    var closes = 0
    val env = object : TaskEnvironment {
      override val descriptor = "partial"
      override fun install(targetDir: Path): LaunchConfig {
        Files.createFile(marker)
        throw original
      }
      override fun close() {
        closes++
        if (failCleanup) throw IOException("environment cleanup failure")
        Files.delete(marker)
      }
    }
    val factory = TestCoreWorkerRuntimeFactory(dir)
    val pool = WorkerPool(WorkerPoolConfig(1, Duration.ofMinutes(10)), factory)
    try {
      pool.start()
      val error = assertFailsWith<IllegalArgumentException> { pool.post(TestCommand(), env, "first") }
      assertEquals(original.message, error.message)
      assertEquals(listOf("environment cleanup failure"), error.suppressed.map { it.message })
      assertEquals(1, closes)
      assertTrue(Files.exists(marker))
      withTimeout(5_000) { pool.post(TestCommand(), affinityKey = "next") }
      assertEquals(2, factory.runtimes.size)
      assertFalse(factory.runtimes.first().alive())
      assertTrue(factory.runtimes.last().alive())
      failCleanup = false
      pool.close()
      assertEquals(2, closes)
      assertFalse(Files.exists(marker))
    } finally {
      failCleanup = false
      pool.close()
    }
  }

  @Test
  fun `factory failure releases its reservation`(@TempDir dir: Path) = runBlocking {
    val core = CoreWorkerRuntime(dir.resolve("worker.sock"), "factory-${UUID.randomUUID()}", TestExecuteService())
    var attempts = 0
    val factory = object : WorkerRuntimeFactory {
      override fun create(): WorkerRuntime {
        if (attempts++ == 0) throw IOException("factory failure")
        return core
      }
    }
    WorkerPool(WorkerPoolConfig(1, Duration.ofMinutes(10)), factory).use { pool ->
      pool.start()
      assertFailsWith<IOException> { pool.post(TestCommand(), affinityKey = "task") }
      withTimeout(5_000) { pool.post(TestCommand(), affinityKey = "task") }
      assertEquals(2, attempts)
    }
  }

  @Test
  fun `slow retirement does not block an independent worker`(@TempDir dir: Path) = runBlocking {
    val executing = CompletableDeferred<Unit>()
    val stopping = CompletableDeferred<Unit>()
    val releaseStop = CompletableDeferred<Unit>()
    val cores = mutableListOf<CoreWorkerRuntime>()
    val factory = object : WorkerRuntimeFactory {
      override fun create(): WorkerRuntime {
        val index = cores.size
        val core = CoreWorkerRuntime(dir.resolve("$index.sock"), "parallel-${UUID.randomUUID()}",
          object : SandboxEngineGrpcKt.SandboxEngineCoroutineImplBase() {
            override suspend fun execute(request: ExecuteRequest): ExecuteResponse {
              if (index == 0) { executing.complete(Unit); awaitCancellation() }
              return ExecuteResponse.getDefaultInstance()
            }
          })
        cores.add(core)
        return object : WorkerRuntime by core {
          override suspend fun stop() {
            if (index == 0) { stopping.complete(Unit); releaseStop.await() }
            core.stop()
          }
        }
      }
    }
    val pool = WorkerPool(WorkerPoolConfig(2, Duration.ofMinutes(10)), factory)
    pool.start()
    val first = launch { pool.post(TestCommand(), affinityKey = "first") }
    try {
      withTimeout(5_000) { executing.await() }
      pool.post(TestCommand(), affinityKey = "second")
      first.cancel()
      withTimeout(5_000) { stopping.await() }
      withTimeout(5_000) { pool.post(TestCommand(), affinityKey = "second") }
      assertFalse(first.isCompleted)
      assertEquals(2, cores.size)
    } finally {
      releaseStop.complete(Unit)
      first.cancelAndJoin()
      pool.close()
      cores.forEach { it.close() }
    }
  }
}
