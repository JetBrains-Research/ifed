package org.jetbrains.ifed.engine.sandbox.pool

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.jetbrains.ifed.engine.api.server.LaunchConfig
import org.jetbrains.ifed.engine.sandbox.api.WorkerRuntime
import org.jetbrains.ifed.engine.sandbox.api.WorkerRuntimeFactory
import org.jetbrains.ifed.engine.sandbox.worker.CoreWorkerRuntime
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.assertTrue
import kotlin.test.assertFalse

/**
 * A worker whose backend comes up, then parks before [WorkerRuntime.start] returns — the window in
 * which the pool holds the worker in neither `stopped`, `idle` nor `busy`.
 */
private class GatedRuntime(
  private val delegate: CoreWorkerRuntime,
  private val spawned: CountDownLatch,
  private val gate: CountDownLatch,
) : WorkerRuntime {
  @Volatile
  var started = false

  override val workerId: String get() = delegate.workerId

  override suspend fun start(launch: LaunchConfig): Path {
    val path = delegate.start(launch)
    started = true
    spawned.countDown()
    withContext(Dispatchers.IO) { gate.await(15, TimeUnit.SECONDS) }
    return path
  }

  override suspend fun stop() = delegate.stop()
  override suspend fun wait() = delegate.wait()
  override fun alive() = delegate.alive()
}

class WorkerPoolCloseDuringStartupTest {

  @Test
  fun `cancelled startup releases the live backend and pool capacity`(@TempDir dir: Path) = runBlocking {
    val spawned = CompletableDeferred<Unit>()
    val core = CoreWorkerRuntime(dir.resolve("cancel.sock"), "cancel-start", TestExecuteService())
    val stalled = object : WorkerRuntime by core {
      override suspend fun start(launch: LaunchConfig): Path {
        core.start(launch)
        spawned.complete(Unit)
        awaitCancellation()
      }
    }
    var created = 0
    val factory = object : WorkerRuntimeFactory {
      override fun create(): WorkerRuntime = if (created++ == 0) stalled else
        CoreWorkerRuntime(dir.resolve("recovered.sock"), "recovered-start", TestExecuteService())
    }
    WorkerPool(WorkerPoolConfig(1, Duration.ofMinutes(1)), factory).use { pool ->
      pool.start()
      val post = launch { pool.post(TestCommand(), affinityKey = "") }
      withTimeout(10_000) { spawned.await() }
      post.cancelAndJoin()
      assertFalse(core.alive())
      withTimeout(10_000) { pool.post(TestCommand(), affinityKey = "") }
      assertTrue(created >= 2)
    }
  }

  @Test
  fun closeWaitsForStartupInFlight(@TempDir tempDir: Path) = runBlocking(Dispatchers.Default) {
    val spawned = CountDownLatch(1)
    val gate = CountDownLatch(1)
    val created = mutableListOf<GatedRuntime>()
    val factory = object : WorkerRuntimeFactory {
      private var counter = 0
      override fun create(): WorkerRuntime {
        val id = ++counter
        Files.createDirectories(tempDir.resolve("worker-$id"))
        val runtime = GatedRuntime(
          CoreWorkerRuntime(tempDir.resolve("worker-$id.sock"), "worker-$id", TestExecuteService()),
          spawned,
          gate,
        )
        synchronized(created) { created.add(runtime) }
        return runtime
      }
    }

    val pool = WorkerPool(WorkerPoolConfig(workerCount = 1, idleTimeout = Duration.ofMinutes(10)), factory)
    pool.start()

    val post = launch { runCatching { pool.post(TestCommand(), affinityKey = "") } }
    assertTrue(spawned.await(10, TimeUnit.SECONDS), "worker backend never came up")

    // close() blocks internally (runBlocking), so it must not run on this coroutine.
    val closer = launch(Dispatchers.IO) { pool.close() }
    delay(500)
    assertTrue(closer.isActive, "close() returned while a worker startup was still in flight")

    gate.countDown()
    closer.join()
    post.join()

    val leaked = synchronized(created) { created.filter { it.started && it.alive() } }
    assertTrue(leaked.isEmpty(), "worker still running after close(): ${leaked.map { it.workerId }}")
  }
}
