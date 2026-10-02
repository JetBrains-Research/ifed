package org.jetbrains.ifed.agent.core

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.mockk.clearAllMocks
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.artifactStorage.factory.createArtifactStorage
import org.jetbrains.ifed.assigner.api.http.DependencyResolveResponse
import org.jetbrains.ifed.common.std.TarGz
import org.jetbrains.ifed.assigner.api.http.AgentAssignment
import org.jetbrains.ifed.assigner.api.http.AssignerAgentApi
import org.jetbrains.ifed.assigner.client.AssignerUnavailableException
import org.jetbrains.ifed.common.types.Capabilities
import org.jetbrains.ifed.common.types.EngineCapabilities
import org.jetbrains.ifed.common.types.HardwareCapabilities
import org.jetbrains.ifed.common.types.SystemCapabilities
import org.jetbrains.ifed.dataset.api.DatasetMetadata
import org.jetbrains.ifed.dataset.api.DatasetStorage
import org.jetbrains.ifed.dataset.api.RetentionPolicy
import org.jetbrains.ifed.engine.api.common.ExecutionEngineType
import org.jetbrains.ifed.population.Version
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.nio.file.Files
import kotlin.io.path.readText
import kotlin.test.assertFailsWith
import org.slf4j.LoggerFactory
import java.io.IOException
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * Covers the bootstrap the factory could not finish because the assigner was down: the loop retries it
 * with a growing wait, adopts the capabilities it finally proves, and never blocks dataset writing.
 */
class AgentRuntimeBootstrapRetryTest {

  private val runtimeLogger = LoggerFactory.getLogger(AgentRuntime::class.java) as Logger
  private val events = ListAppender<ILoggingEvent>().also { it.start() }

  @AfterEach
  fun cleanup() {
    runtimeLogger.detachAppender(events)
    clearAllMocks()
  }

  @Test
  fun `a failing bootstrap is retried with a growing wait and adopts the capabilities it proves`() =
    runTest(timeout = 30.seconds) {
      val assigner = mockk<AssignerAgentApi>(relaxed = true)
      coEvery { assigner.assign(any()) } returns AgentAssignment("agent-1", emptyList())
      val attempts = AtomicInteger()
      val bootstrap: suspend () -> Capabilities = {
        if (attempts.incrementAndGet() <= 2) throw AssignerUnavailableException(5, IOException("connect timed out"))
        capabilities(EngineCapabilities(kotlin = true, pytorch = true))
      }

      val runtime = runtime(assigner, storage(), bootstrap = bootstrap)
      runtimeLogger.addAppender(events)
      try {
        // nothing has proved an engine yet, so a readiness probe must not claim one
        assertEquals(emptySet(), runtime.status().engines)
        runtime.start()
        // the waits are real, not virtual: the loop retries on Dispatchers.Default
        withContext(Dispatchers.IO) {
          withTimeout(20.seconds) { while (runtime.status().engines.isEmpty()) delay(10) }
        }
      } finally {
        runtime.stop()
      }

      assertEquals(setOf(ExecutionEngineType.KOTLIN, ExecutionEngineType.PYTORCH), runtime.status().engines)
      val logged = events.list.toList()
      assertTrue(logged.none { it.level == Level.ERROR }, "unexpected ERROR: ${logged.map { it.formattedMessage }}")
      val retries = logged.filter { it.formattedMessage.startsWith("Agent startup failed [stage=BOOTSTRAP") }
      assertEquals(2, retries.size, "expected two retry lines, got ${retries.map { it.formattedMessage }}")
      assertTrue(retries[0].formattedMessage.contains("category=NETWORK"), retries[0].formattedMessage)
      assertTrue(retries[0].formattedMessage.contains("retrying in 100ms"), retries[0].formattedMessage)
      assertTrue(retries[1].formattedMessage.contains("failures=2"), retries[1].formattedMessage)
      assertTrue(retries[1].formattedMessage.contains("retrying in 200ms"), retries[1].formattedMessage)
      // an outage is not a defect: its stack names ktor, and it repeats once per attempt
      assertTrue(retries.none { it.throwableProxy != null }, "an outage warning must carry no stack")
    }

  @Test
  fun `datasets keep collecting while the bootstrap is still failing`() = runTest(timeout = 30.seconds) {
    val assigner = mockk<AssignerAgentApi>(relaxed = true)
    val attempts = AtomicInteger()
    val secondAttempt = CompletableDeferred<Unit>()
    val bootstrap: suspend () -> Capabilities = {
      if (attempts.incrementAndGet() == 2) secondAttempt.complete(Unit)
      throw AssignerUnavailableException(5, IOException("connect timed out"))
    }

    val datasets = storage()
    val runtime = runtime(assigner, datasets, bootstrap = bootstrap)
    try {
      runtime.start()
      secondAttempt.await()
      withContext(Dispatchers.IO) { runtime.dataset("Clicks", mapOf("userId" to "int64")).close() }

      assertEquals(listOf("Clicks"), datasets.list().map { it.id.name }, "the writer never reached the storage")
    } finally {
      runtime.stop()
    }

    // the loop never polls on unproven capabilities, so no task can be assigned or filtered
    coVerify(exactly = 0) { assigner.assign(any()) }
  }

  @Test
  fun `artifact recovery installs dependencies before capabilities are advertised`(@TempDir temp: Path) = runTest(timeout = 30.seconds) {
    val spec = ArtifactStorageSpec.Fs(Files.createDirectories(temp.resolve("storage")))
    val tar = temp.resolve("bridge.tar.gz")
    TarGz.create(tar, mapOf("lib.so" to "verified".toByteArray()))
    val ref = createArtifactStorage(spec).use { it.upload(tar, "bridge.tar.gz") }
    val assigner = mockk<AssignerAgentApi>(relaxed = true)
    coEvery { assigner.assign(any()) } returns AgentAssignment("agent-1", emptyList())
    coEvery { assigner.resolveDependencies(any()) } returnsMany listOf(
      DependencyResolveResponse(spec, mapOf("mylib" to ref.copy(path = "missing"))),
      DependencyResolveResponse(spec, mapOf("mylib" to ref)),
    )
    val resolver = DependencyResolver(temp.resolve("cache"), assigner, SystemCapabilities(os = "linux", arch = "x86_64"),
      resourceClassLoader = object : ClassLoader(null) {})
    resolver.use {
      assertFailsWith<DependencyResolutionException> { resolver.resolveAll() }
      val diagnoses = AtomicInteger()
      val runtime = runtime(assigner, storage()) {
        val installation = resolver.resolveAll()
        assertEquals("verified", installation.libraryDir.resolve("lib.so").readText())
        diagnoses.incrementAndGet()
        capabilities(EngineCapabilities(kotlin = true, pytorch = true))
      }
      try {
        assertEquals(emptySet(), runtime.status().engines)
        runtime.start()
        withContext(Dispatchers.IO) {
          withTimeout(20.seconds) { while (runtime.status().engines.isEmpty()) delay(10) }
        }
        assertEquals(setOf(ExecutionEngineType.KOTLIN, ExecutionEngineType.PYTORCH), runtime.status().engines)
        assertEquals(1, diagnoses.get())
        coVerify(exactly = 2) { assigner.resolveDependencies(any()) }
      } finally {
        runtime.stop()
      }
    }
  }

  @Test
  fun `executor startup retries with backoff before polling without repeating bootstrap`() = runTest(timeout = 30.seconds) {
    val assigner = mockk<AssignerAgentApi>(relaxed = true)
    val executor = mockk<TaskExecutor>(relaxed = true)
    val attempts = AtomicInteger()
    val bootstraps = AtomicInteger()
    val executorEntered = CompletableDeferred<Unit>()
    val releaseExecutor = CompletableDeferred<Unit>()
    val polled = CompletableDeferred<Unit>()
    coEvery { executor.start() } coAnswers {
      executorEntered.complete(Unit)
      releaseExecutor.await()
      if (attempts.incrementAndGet() <= 2) throw IOException("transport unavailable")
    }
    coEvery { assigner.assign(any()) } coAnswers {
      polled.complete(Unit)
      awaitCancellation()
    }
    val runtime = runtime(assigner, storage(), executor) {
      bootstraps.incrementAndGet()
      capabilities(EngineCapabilities(kotlin = true))
    }
    runtimeLogger.addAppender(events)
    try {
      runtime.start()
      executorEntered.await()
      assertTrue(runtime.status().engines.isEmpty())
      coVerify(exactly = 0) { assigner.assign(any()) }
      releaseExecutor.complete(Unit)
      polled.await()
      assertEquals(setOf(ExecutionEngineType.KOTLIN), runtime.status().engines)
    } finally {
      runtime.stop()
    }
    assertEquals(1, bootstraps.get())
    assertEquals(3, attempts.get())
    val retries = events.list.filter { it.formattedMessage.startsWith("Agent startup failed [stage=EXECUTOR") }
    assertEquals(2, retries.size)
    assertTrue(retries[0].formattedMessage.contains("retrying in 100ms"))
    assertTrue(retries[1].formattedMessage.contains("retrying in 200ms"))
    assertTrue(events.list.none { it.level == Level.ERROR || it.throwableProxy != null })
  }

  @Test
  fun `executor failure retries when no deferred bootstrap is present`() = runTest(timeout = 30.seconds) {
    val assigner = mockk<AssignerAgentApi>(relaxed = true)
    val executor = mockk<TaskExecutor>(relaxed = true)
    val attempts = AtomicInteger()
    val polled = CompletableDeferred<Unit>()
    coEvery { executor.start() } coAnswers {
      if (attempts.incrementAndGet() == 1) throw IOException("transport unavailable")
    }
    coEvery { assigner.assign(any()) } coAnswers { polled.complete(Unit); awaitCancellation() }
    val runtime = runtime(assigner, storage(), executor)
    try {
      runtime.start()
      polled.await()
    } finally {
      runtime.stop()
    }
    assertEquals(2, attempts.get())
  }

  @Test
  fun `stop cancels startup backoff without polling or retrying`() = runTest(timeout = 30.seconds) {
    for (stage in listOf("BOOTSTRAP", "EXECUTOR")) {
      val assigner = mockk<AssignerAgentApi>(relaxed = true)
      val executor = mockk<TaskExecutor>(relaxed = true)
      val backingOff = CompletableDeferred<Unit>()
      val observer = object : ListAppender<ILoggingEvent>() {
        override fun append(event: ILoggingEvent) {
          if (event.formattedMessage.startsWith("Agent startup failed [stage=$stage")) backingOff.complete(Unit)
        }
      }.also { it.start(); runtimeLogger.addAppender(it) }
      val attempts = AtomicInteger()
      val failure: suspend () -> Unit = {
        attempts.incrementAndGet()
        throw IOException("startup unavailable")
      }
      if (stage == "EXECUTOR") coEvery { executor.start() } coAnswers { failure() }
      val bootstrap: (suspend () -> Capabilities)? = if (stage == "BOOTSTRAP") {
        { failure(); capabilities(EngineCapabilities()) }
      } else null
      val runtime = runtime(assigner, storage(), executor, Duration.ofMinutes(1), bootstrap)
      try {
        runtime.start()
        backingOff.await()
        withContext(Dispatchers.Default) { withTimeout(5.seconds) { runtime.stop() } }
      } finally {
        runtime.stop()
        runtimeLogger.detachAppender(observer)
        observer.stop()
      }
      assertEquals(1, attempts.get(), stage)
      coVerify(exactly = 0) { assigner.assign(any()) }
      if (stage == "BOOTSTRAP") coVerify(exactly = 0) { executor.start() }
    }
  }

  @Test
  fun `startup cancellation is not retried or logged as failure`() = runTest(timeout = 30.seconds) {
    val assigner = mockk<AssignerAgentApi>(relaxed = true)
    val executor = mockk<TaskExecutor>(relaxed = true)
    val entered = CompletableDeferred<Unit>()
    coEvery { executor.start() } coAnswers {
      entered.complete(Unit)
      throw CancellationException("startup cancelled")
    }
    val runtime = runtime(assigner, storage(), executor)
    runtimeLogger.addAppender(events)
    try {
      runtime.start()
      entered.await()
    } finally {
      runtime.stop()
    }
    coVerify(exactly = 1) { executor.start() }
    coVerify(exactly = 0) { assigner.assign(any()) }
    assertTrue(events.list.none { it.level.isGreaterOrEqual(Level.WARN) })
  }

  private fun capabilities(engine: EngineCapabilities) = Capabilities(
    system = SystemCapabilities(os = "linux", arch = "amd64"),
    hardware = HardwareCapabilities(cpuCount = 2, memoryMb = 512, gpu = false),
    engine = engine,
  )

  // a writer publishes its dataset to list() only when openToWrite returns, as .meta does in real storage
  private fun storage(): DatasetStorage {
    val datasets = mockk<DatasetStorage>(relaxed = true)
    val visible = AtomicReference(emptyList<DatasetMetadata>())
    every { datasets.list() } answers { visible.get() }
    every { datasets.openToWrite(any()) } answers {
      val meta = firstArg<DatasetMetadata>()
      visible.updateAndGet { live -> if (live.any { it.id == meta.id }) live else live + meta }
      mockk(relaxed = true)
    }
    return datasets
  }

  private fun runtime(
    assigner: AssignerAgentApi,
    datasets: DatasetStorage,
    executor: TaskExecutor = mockk(relaxed = true),
    retryDelay: Duration = Duration.ofMillis(100),
    bootstrap: (suspend () -> Capabilities)? = null,
  ): AgentRuntime {
    val ctx = AgentRuntimeContext(
      population = "test-pop",
      version = Version(major = 1, minor = 0, patch = 0),
      retryDelay = retryDelay,
      datasetRetention = RetentionPolicy(),
      // what the factory could prove without the assigner: no engine
      capabilities = capabilities(EngineCapabilities()),
    )
    return AgentRuntime(
      ctx, assigner, executor, mockk(relaxed = true), datasets, SystemLoadDetectorNoOp(),
      bootstrap = bootstrap,
    )
  }
}
