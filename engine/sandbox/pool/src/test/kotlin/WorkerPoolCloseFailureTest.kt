package org.jetbrains.ifed.engine.sandbox.pool

import kotlinx.coroutines.*
import kotlinx.coroutines.channels.ClosedReceiveChannelException
import org.jetbrains.ifed.engine.api.server.LaunchConfig
import org.jetbrains.ifed.engine.sandbox.api.WorkerRuntime
import org.jetbrains.ifed.engine.sandbox.api.WorkerRuntimeFactory
import org.jetbrains.ifed.engine.sandbox.common.WorkerTransport
import org.jetbrains.ifed.engine.sandbox.worker.CoreWorkerRuntime
import org.jetbrains.ifed.sandbox.ExecuteRequest
import org.jetbrains.ifed.sandbox.ExecuteResponse
import org.jetbrains.ifed.sandbox.SandboxEngineGrpcKt
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.io.IOException
import java.nio.file.Path
import java.time.Duration
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*

class WorkerPoolCloseFailureTest {
  private class Runtime(dir: Path, index: Int) {
    val entered = CompletableDeferred<Unit>()
    val release = CompletableDeferred<Unit>()
    val stops = AtomicInteger()
    val failure = IOException("injected cleanup failure $index")
    var afterStart: suspend () -> Unit = {}
    var beforeStop: suspend () -> Unit = {}
    var failStop = false
    var failBeforeStop = false
    val core = CoreWorkerRuntime(dir.resolve("$index.sock"), "close-${UUID.randomUUID()}",
      object : SandboxEngineGrpcKt.SandboxEngineCoroutineImplBase() {
        override suspend fun execute(request: ExecuteRequest): ExecuteResponse {
          entered.complete(Unit)
          release.await()
          return ExecuteResponse.getDefaultInstance()
        }
      })
    val worker = object : WorkerRuntime by core {
      override suspend fun start(launch: LaunchConfig): Path {
        val socket = core.start(launch)
        afterStart()
        return socket
      }
      override suspend fun stop() {
        stops.incrementAndGet()
        beforeStop()
        if (failStop && failBeforeStop) throw failure
        core.stop()
        if (failStop) throw failure
      }
    }
  }

  private class Fixture(dir: Path, count: Int) : AutoCloseable {
    val runtimes = List(count) { Runtime(dir, it) }
    val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    var created = 0
    val pool = WorkerPool(WorkerPoolConfig(count, Duration.ofMinutes(10)), object : WorkerRuntimeFactory {
      override fun create(): WorkerRuntime = runtimes[created++].worker
    }, scope)

    suspend fun assertResourcesClosed() {
      assertFalse(scope.isActive)
      val transport = WorkerPool::class.java.getDeclaredField("transport").let {
        it.isAccessible = true
        it.get(pool) as WorkerTransport
      }
      withTimeout(5_000) {
        while (!transport.eventLoopGroup.isTerminated) delay(10)
      }
    }

    override fun close() {
      runtimes.forEach { it.failStop = false; it.release.complete(Unit) }
      try { pool.close() }
      finally { runtimes.forEach { it.core.close() } }
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = [false, true])
  fun `shutdown attempts all workers and retries only failures`(keepBusy: Boolean, @TempDir dir: Path) = runBlocking {
    Fixture(dir, 3).use { fixture ->
      val pool = fixture.pool
      val (first, second, third) = fixture.runtimes
      pool.start()
      val firstTask = async { runCatching { pool.post(TestCommand(), affinityKey = "same") } }
      withTimeout(5_000) { first.entered.await() }
      val secondTask = async { pool.post(TestCommand(), affinityKey = "same") }
      withTimeout(5_000) { second.entered.await() }
      third.release.complete(Unit)
      pool.post(TestCommand(), affinityKey = "same")
      second.release.complete(Unit)
      withTimeout(5_000) { secondTask.await() }
      if (!keepBusy) {
        first.release.complete(Unit)
        assertTrue(withTimeout(5_000) { firstTask.await() }.isSuccess)
      }
      third.failStop = true
      third.failBeforeStop = true
      second.failStop = true

      val failure = assertFailsWith<IOException> { pool.close() }
      assertEquals(third.failure.message, failure.message)
      assertEquals(listOf(second.failure.message), failure.suppressed.map { it.message })
      assertEquals(listOf(1, 1, 1), fixture.runtimes.map { it.stops.get() })
      assertFalse(first.core.alive())
      assertFalse(second.core.alive())
      assertTrue(third.core.alive())
      withTimeout(5_000) { firstTask.await() }
      fixture.assertResourcesClosed()

      second.failStop = false
      third.failStop = false
      pool.close()
      pool.close()
      assertEquals(listOf(1, 2, 2), fixture.runtimes.map { it.stops.get() })
      assertTrue(fixture.runtimes.none { it.core.alive() })
      assertFailsWith<ClosedReceiveChannelException> { pool.post(TestCommand(), affinityKey = "same") }
      assertEquals(3, fixture.created)
    }
  }

  @Test
  fun `failed shutdown wakes queued callers and retains busy worker after task returns`(@TempDir dir: Path) = runBlocking {
    Fixture(dir, 1).use { fixture ->
      val pool = fixture.pool
      val runtime = fixture.runtimes.single()
      pool.start()
      val active = async { runCatching { pool.post(TestCommand(), affinityKey = "same") } }
      withTimeout(5_000) { runtime.entered.await() }
      val queued = async(start = CoroutineStart.UNDISPATCHED) {
        runCatching { pool.post(TestCommand(), affinityKey = "same") }
      }
      assertFalse(queued.isCompleted)
      runtime.failStop = true
      runtime.failBeforeStop = true
      assertEquals(runtime.failure.message, assertFailsWith<IOException> { pool.close() }.message)
      assertIs<ClosedReceiveChannelException>(withTimeout(5_000) { queued.await() }.exceptionOrNull())
      assertTrue(withTimeout(5_000) { active.await() }.isFailure)
      assertEquals(1, fixture.created)
      assertEquals(1, runtime.stops.get())
      assertTrue(runtime.core.alive())
      fixture.assertResourcesClosed()

      runtime.failStop = false
      pool.close()
      assertEquals(2, runtime.stops.get())
      assertFalse(runtime.core.alive())
    }
  }

  @Test
  fun `worker finishing startup during shutdown is retained if stop fails`(@TempDir dir: Path) = runBlocking {
    Fixture(dir, 1).use { fixture ->
      val pool = fixture.pool
      val runtime = fixture.runtimes.single()
      val spawned = CompletableDeferred<Unit>()
      val finishStart = CompletableDeferred<Unit>()
      runtime.afterStart = {
        spawned.complete(Unit)
        finishStart.await()
      }
      runtime.failStop = true
      runtime.failBeforeStop = true
      pool.start()
      val starting = async { runCatching { pool.post(TestCommand(), affinityKey = "same") } }
      try {
        withTimeout(5_000) { spawned.await() }
        val queued = async(start = CoroutineStart.UNDISPATCHED) {
          runCatching { pool.post(TestCommand(), affinityKey = "same") }
        }
        val closing = async(Dispatchers.IO) { runCatching { pool.close() } }
        assertIs<ClosedReceiveChannelException>(withTimeout(5_000) { queued.await() }.exceptionOrNull())
        finishStart.complete(Unit)
        assertIs<IOException>(withTimeout(10_000) { closing.await() }.exceptionOrNull())
        assertTrue(withTimeout(5_000) { starting.await() }.isFailure)
        assertTrue(runtime.core.alive())
        fixture.assertResourcesClosed()
        val previousStops = runtime.stops.get()
        runtime.failStop = false
        pool.close()
        pool.close()
        assertEquals(previousStops + 1, runtime.stops.get())
        assertFalse(runtime.core.alive())
      } finally {
        finishStart.complete(Unit)
        starting.cancelAndJoin()
      }
    }
  }

  @Test
  fun `concurrent shutdown calls stop each worker once`(@TempDir dir: Path) = runBlocking {
    Fixture(dir, 1).use { fixture ->
      val pool = fixture.pool
      val runtime = fixture.runtimes.single()
      val stopping = CompletableDeferred<Unit>()
      val finishStop = CompletableDeferred<Unit>()
      pool.start()
      runtime.release.complete(Unit)
      pool.post(TestCommand(), affinityKey = "same")
      runtime.beforeStop = {
        stopping.complete(Unit)
        finishStop.await()
      }
      val firstClose = async(Dispatchers.IO) { pool.close() }
      try {
        withTimeout(5_000) { stopping.await() }
        val secondStarted = CompletableDeferred<Unit>()
        val secondClose = async(Dispatchers.IO) {
          secondStarted.complete(Unit)
          pool.close()
        }
        withTimeout(5_000) { secondStarted.await() }
        finishStop.complete(Unit)
        withTimeout(10_000) { firstClose.await(); secondClose.await() }
        assertEquals(1, runtime.stops.get())
        assertFalse(runtime.core.alive())
        fixture.assertResourcesClosed()
      } finally {
        finishStop.complete(Unit)
        firstClose.join()
      }
    }
  }

  @Test
  fun `failed shutdown of stopped runtime can be retried`(@TempDir dir: Path) = runBlocking {
    Fixture(dir, 1).use { fixture ->
      val pool = fixture.pool
      val runtime = fixture.runtimes.single()
      pool.start()
      val active = launch { pool.post(TestCommand(), affinityKey = "same") }
      withTimeout(5_000) { runtime.entered.await() }
      active.cancelAndJoin()
      assertFalse(runtime.core.alive())
      assertEquals(1, runtime.stops.get())
      runtime.failStop = true
      assertEquals(runtime.failure.message, assertFailsWith<IOException> { pool.close() }.message)
      fixture.assertResourcesClosed()
      runtime.failStop = false
      pool.close()
      pool.close()
      assertEquals(3, runtime.stops.get())
    }
  }
}
