package org.jetbrains.ifed.engine.sandbox.pool

import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import org.jetbrains.ifed.engine.api.server.LaunchConfig
import org.jetbrains.ifed.engine.sandbox.api.WorkerRuntime
import org.jetbrains.ifed.engine.sandbox.api.WorkerRuntimeFactory
import org.jetbrains.ifed.engine.sandbox.worker.CoreWorkerRuntime
import org.jetbrains.ifed.sandbox.ExecuteRequest
import org.jetbrains.ifed.sandbox.ExecuteResponse
import org.jetbrains.ifed.sandbox.SandboxEngineGrpcKt
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import java.io.IOException
import java.nio.file.Path
import java.time.Duration
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*

class WorkerPoolRecycleFailureTest {
  private class Fixture(dir: Path, idleExpiry: Boolean = false) : AutoCloseable {
    val starts = AtomicInteger()
    val stops = AtomicInteger()
    val executions = AtomicInteger()
    val created = AtomicInteger()
    val stopFinished = Channel<Unit>(Channel.UNLIMITED)
    val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    @Volatile var failStop = false
    var failBeforeStop = false
    var beforeStop: suspend (Int) -> Unit = {}
    val core = CoreWorkerRuntime(dir.resolve("worker.sock"), "recycle-${UUID.randomUUID()}",
      object : SandboxEngineGrpcKt.SandboxEngineCoroutineImplBase() {
        override suspend fun execute(request: ExecuteRequest): ExecuteResponse {
          executions.incrementAndGet()
          return ExecuteResponse.getDefaultInstance()
        }
      })
    private val runtime = object : WorkerRuntime by core {
      override suspend fun start(launch: LaunchConfig): Path {
        starts.incrementAndGet()
        return core.start(launch)
      }
      override suspend fun stop() {
        val attempt = stops.incrementAndGet()
        try {
          beforeStop(attempt)
          if (failStop && failBeforeStop) throw IOException("injected stop failure")
          core.stop()
          if (failStop) throw IOException("injected stop failure")
        } finally {
          stopFinished.trySend(Unit)
        }
      }
    }
    val pool = WorkerPool(
      WorkerPoolConfig(1, if (idleExpiry) Duration.ofMillis(100) else Duration.ofMinutes(10)),
      object : WorkerRuntimeFactory {
        override fun create(): WorkerRuntime {
          check(created.incrementAndGet() == 1) { "Unexpected replacement before cleanup" }
          return runtime
        }
      }, scope,
    )

    suspend fun failRecycle(idleExpiry: Boolean) {
      failStop = true
      pool.start()
      withTimeout(5_000) { pool.post(TestCommand(), affinityKey = "task-a") }
      if (idleExpiry) {
        withTimeout(5_000) { stopFinished.receive() }
        scope.cancel()
      } else {
        withTimeout(5_000) {
          assertFailsWith<IOException> { pool.post(TestCommand(), affinityKey = "task-b") }
        }
      }
    }

    override fun close() {
      failStop = false
      beforeStop = {}
      try { pool.close() }
      finally { core.close() }
    }
  }

  @ParameterizedTest
  @CsvSource("false,false", "false,true", "true,false", "true,true")
  fun `failed recycling blocks reuse until cleanup succeeds`(
    idleExpiry: Boolean, failBeforeStop: Boolean, @TempDir dir: Path,
  ) = runBlocking {
    Fixture(dir, idleExpiry).use { fixture ->
      fixture.failBeforeStop = failBeforeStop
      fixture.failRecycle(idleExpiry)
      assertEquals(failBeforeStop, fixture.core.alive())
      assertEquals(1, fixture.stops.get())
      repeat(2) {
        withTimeout(5_000) {
          assertFailsWith<IOException> { fixture.pool.post(TestCommand(), affinityKey = "task-a") }
        }
      }
      assertEquals(3, fixture.stops.get())
      assertEquals(1, fixture.starts.get())
      assertEquals(1, fixture.executions.get())
      fixture.failStop = false
      withTimeout(5_000) { fixture.pool.post(TestCommand(), affinityKey = "task-c") }
      assertEquals(4, fixture.stops.get())
      assertEquals(2, fixture.starts.get())
      assertEquals(2, fixture.executions.get())
      assertEquals(1, fixture.created.get())
      assertTrue(fixture.core.alive())
    }
  }

  @ParameterizedTest
  @ValueSource(strings = ["recovery", "persistent", "cancel"])
  fun `queued callers wake after recycling fails or is cancelled`(mode: String, @TempDir dir: Path) = runBlocking {
    Fixture(dir).use { fixture ->
      val stopping = CompletableDeferred<Unit>()
      val releaseStop = CompletableDeferred<Unit>()
      fixture.beforeStop = { attempt ->
        if (attempt == 1) {
          stopping.complete(Unit)
          releaseStop.await()
          throw IOException("injected stop failure")
        }
        if (mode == "persistent") throw IOException("persistent stop failure")
      }
      fixture.pool.start()
      fixture.pool.post(TestCommand(), affinityKey = "task-a")
      var firstFailure: Throwable? = null
      val first = launch {
        try { fixture.pool.post(TestCommand(), affinityKey = "task-b") }
        catch (e: Throwable) { firstFailure = e }
      }
      try {
        withTimeout(5_000) { stopping.await() }
        val queued = List(2) {
          async(start = CoroutineStart.UNDISPATCHED) {
            runCatching { fixture.pool.post(TestCommand(), affinityKey = "task-c") }
          }
        }
        try {
          assertTrue(queued.none { it.isCompleted })
          if (mode == "cancel") first.cancel() else releaseStop.complete(Unit)
          withTimeout(5_000) { first.join() }
          if (mode == "cancel") assertIs<CancellationException>(firstFailure)
          else assertIs<IOException>(firstFailure)
          val results = withTimeout(10_000) { queued.awaitAll() }
          if (mode == "persistent") {
            results.forEach { assertIs<IOException>(it.exceptionOrNull()) }
            assertEquals(3, fixture.stops.get())
            assertEquals(1, fixture.executions.get())
            assertEquals(1, fixture.starts.get())
          } else {
            results.forEach { assertTrue(it.isSuccess) }
            assertEquals(2, fixture.stops.get())
            assertEquals(3, fixture.executions.get())
            assertEquals(2, fixture.starts.get())
          }
          assertEquals(1, fixture.created.get())
        } finally {
          queued.forEach { it.cancelAndJoin() }
        }
      } finally {
        releaseStop.complete(Unit)
        first.cancelAndJoin()
      }
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = [false, true])
  fun `shutdown retains failed recycling for later cleanup`(idleExpiry: Boolean, @TempDir dir: Path) = runBlocking {
    Fixture(dir, idleExpiry).use { fixture ->
      fixture.failBeforeStop = true
      fixture.failRecycle(idleExpiry)
      assertFailsWith<IOException> { fixture.pool.close() }
      assertEquals(2, fixture.stops.get())
      assertTrue(fixture.core.alive())
      fixture.failStop = false
      fixture.pool.close()
      fixture.pool.close()
      assertEquals(3, fixture.stops.get())
      assertFalse(fixture.core.alive())
    }
  }
}
