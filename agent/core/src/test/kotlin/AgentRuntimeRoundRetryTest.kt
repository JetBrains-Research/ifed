package org.jetbrains.ifed.agent.core

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.mockk.clearAllMocks
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.assigner.api.http.AssignerAgentApi
import org.jetbrains.ifed.assigner.client.AssignerUnavailableException
import org.jetbrains.ifed.common.types.Capabilities
import org.jetbrains.ifed.common.types.EngineCapabilities
import org.jetbrains.ifed.common.types.HardwareCapabilities
import org.jetbrains.ifed.common.types.SystemCapabilities
import org.jetbrains.ifed.dataset.api.DatasetStorage
import org.jetbrains.ifed.dataset.api.RetentionPolicy
import org.jetbrains.ifed.population.Version
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import java.io.IOException
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * Covers what a failing round does to the loop: the failure must surface in the loop's own handler
 * (not in the scope's exception handler), retry with a growing wait, and pick its log level by category.
 */
class AgentRuntimeRoundRetryTest {

  private val runtimeLogger = LoggerFactory.getLogger(AgentRuntime::class.java) as Logger
  private val events = ListAppender<ILoggingEvent>().also { it.start() }

  @AfterEach
  fun cleanup() {
    runtimeLogger.detachAppender(events)
    clearAllMocks()
  }

  @Test
  fun `a network round failure is retried with a growing wait and never logged as an error`() =
    runTest(timeout = 30.seconds) {
      val assigner = mockk<AssignerAgentApi>(relaxed = true)
      val attempts = AtomicInteger()
      val thirdAttempt = CompletableDeferred<Unit>()
      coEvery { assigner.assign(any()) } coAnswers {
        if (attempts.incrementAndGet() == 3) thirdAttempt.complete(Unit)
        throw AssignerUnavailableException(5, IOException("connect timed out"))
      }

      val runtime = createRuntime(assigner)
      runtimeLogger.addAppender(events)
      runtime.start()
      thirdAttempt.await()
      runtime.stop()

      val logged = events.list.toList()
      assertTrue(logged.none { it.level == Level.ERROR }, "unexpected ERROR: ${logged.map { it.formattedMessage }}")
      val retries = logged.filter { it.formattedMessage.contains("retrying in") }.map { it.formattedMessage }
      assertTrue(retries.size >= 2, "expected at least two retry lines, got $retries")
      assertTrue(retries[0].contains("category=NETWORK"), retries[0])
      assertTrue(retries[0].contains("retrying in 100ms"), retries[0])
      assertTrue(retries[1].contains("retrying in 200ms"), retries[1])
      assertTrue(retries[1].contains("failures=2"), retries[1])
    }

  @Test
  fun `an unexpected round failure is reported once as an error and then as a warning`() =
    runTest(timeout = 30.seconds) {
      val assigner = mockk<AssignerAgentApi>(relaxed = true)
      val attempts = AtomicInteger()
      val thirdAttempt = CompletableDeferred<Unit>()
      coEvery { assigner.assign(any()) } coAnswers {
        if (attempts.incrementAndGet() == 3) thirdAttempt.complete(Unit)
        throw IllegalStateException("boom")
      }

      val runtime = createRuntime(assigner)
      runtimeLogger.addAppender(events)
      runtime.start()
      thirdAttempt.await()
      runtime.stop()

      val logged = events.list.toList()
      val errors = logged.filter { it.level == Level.ERROR }
      assertEquals(1, errors.size, "expected one ERROR, got ${errors.map { it.formattedMessage }}")
      assertTrue(errors.single().formattedMessage.contains("category=UNKNOWN"), errors.single().formattedMessage)
      assertTrue(errors.single().throwableProxy != null, "the first failure must carry a stack")
      assertTrue(
        logged.any { it.level == Level.WARN && it.formattedMessage.contains("Round still failing") },
        "repeats must be warnings: ${logged.map { "${it.level} ${it.formattedMessage}" }}",
      )
      // repeats must not reach the crash reporter, which keys on an ERROR carrying a throwable
      assertTrue(logged.none { it.formattedMessage.contains("Unhandled exception") })
    }

  private fun createRuntime(assigner: AssignerAgentApi): AgentRuntime {
    val datasets = mockk<DatasetStorage>(relaxed = true)
    every { datasets.list() } returns emptyList()
    val ctx = AgentRuntimeContext(
      population = "test-pop",
      version = Version(major = 1, minor = 0, patch = 0),
      retryDelay = Duration.ofMillis(100),
      datasetRetention = RetentionPolicy(),
      capabilities = Capabilities(
        system = SystemCapabilities(os = "linux", arch = "amd64"),
        hardware = HardwareCapabilities(cpuCount = 2, memoryMb = 512, gpu = false),
        engine = EngineCapabilities(pytorch = false),
      ),
    )
    return AgentRuntime(ctx, assigner, mockk(relaxed = true), mockk(relaxed = true), datasets, SystemLoadDetectorNoOp())
  }
}
