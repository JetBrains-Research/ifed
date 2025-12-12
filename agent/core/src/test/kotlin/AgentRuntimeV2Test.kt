package org.jetbrains.ifed.agent.core

import io.mockk.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.assigner.api.http.AgentAssignment
import org.jetbrains.ifed.assigner.client.AssignerClient
import org.jetbrains.ifed.dataset.api.DatasetStorage
import org.jetbrains.ifed.population.Version
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.time.Duration
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

class AgentRuntimeV2Test {

  @AfterEach
  fun cleanup() {
    clearAllMocks()
  }

  @Test
  fun `status returns alive agent`() = runTest {
    val (runtime, _) = createRuntime()

    val status = runtime.status()

    assertTrue(status.alive)
    assertEquals(null, status.exitCode)
  }

  @Test
  fun `start launches background job`() = runTest(timeout = 2000.milliseconds) {
    val assigner = mockk<AssignerClient>()
    var assignCallCount = 0
    coEvery { assigner.assign(any()) } coAnswers {
      assignCallCount++
      AgentAssignment("agent-1", emptyList(), Duration.ofMillis(10))
    }

    val (runtime, _) = createRuntime(assigner = assigner)
    runtime.start()
    delay(100)

    runtime.stop()

    assertTrue(assignCallCount >= 1, "Expected at least 1 assign call, got $assignCallCount")
  }

  @Test
  fun `stop cancels background job and returns stopped status`() =
    runTest(timeout = 2000.milliseconds) {
      val assigner = mockk<AssignerClient>()
      coEvery { assigner.assign(any()) } coAnswers {
        delay(10)
        AgentAssignment("agent-1", emptyList(), Duration.ofMillis(100))
      }

      val (runtime, _) = createRuntime(assigner = assigner)
      runtime.start()
      delay(50)

      val status = runtime.stop()

      assertFalse(status.alive)
      assertEquals(0, status.exitCode)
    }

  @Test
  fun `close stops runtime and closes history`() = runTest {
    val history = mockk<TaskHistory>(relaxed = true)
    val assigner = mockk<AssignerClient>()
    coEvery { assigner.assign(any()) } returns AgentAssignment("agent-1", emptyList(), Duration.ofMillis(100))

    val (runtime, _) = createRuntime(assigner = assigner, history = history)
    runtime.start()
    delay(50)

    runtime.close()

    verify { history.close() }
  }

  @Test
  fun `runtime processes assignment delay`() = runTest(timeout = 5000.milliseconds) {
    val assigner = mockk<AssignerClient>()
    val assignCalled = kotlinx.coroutines.CompletableDeferred<Unit>()

    coEvery { assigner.assign(any()) } coAnswers {
      assignCalled.complete(Unit)
      AgentAssignment("agent-1", emptyList(), Duration.ofMillis(10))
    }

    val (runtime, _) = createRuntime(assigner = assigner)
    runtime.start()

    // Wait for the assign to actually be called
    assignCalled.await()

    runtime.stop()

    coVerify(atLeast = 1) { assigner.assign(any()) }
  }

  @Test
  fun `runtime respects system load detector`() = runTest(timeout = 3000.milliseconds) {
    val assigner = mockk<AssignerClient>()
    val supervisor = mockk<SystemLoadDetector>()
    var roundStarted = false

    coEvery { assigner.assign(any()) } coAnswers {
      roundStarted = true
      delay(500) // Long running round
      AgentAssignment("agent-1", emptyList(), Duration.ofMillis(100))
    }

    coEvery { supervisor.waitForHighLoad() } coAnswers {
      delay(100) // Simulate high load after 100ms
    }
    coEvery { supervisor.waitForLowLoad() } coAnswers {
      delay(50)
    }

    val (runtime, _) = createRuntime(assigner = assigner, supervisor = supervisor)
    runtime.start()
    delay(200) // Give time for high load to trigger

    runtime.stop()

    assertTrue(roundStarted)
    coVerify(atLeast = 1) { supervisor.waitForHighLoad() }
  }

  private fun createRuntime(
    assigner: AssignerClient = mockk(relaxed = true),
    executor: TaskExecutor = mockk(relaxed = true),
    history: TaskHistory = mockk(relaxed = true),
    datasets: DatasetStorage = mockk(relaxed = true),
    supervisor: SystemLoadDetector = SystemLoadDetectorNoOp(),
    retryDelay: Duration = Duration.ofMillis(100)
  ): Pair<AgentRuntimeV2, AgentRuntimeV2Context> {
    val ctx = AgentRuntimeV2Context(
      population = "test-pop",
      version = Version(major = 1, minor = 0, patch = 0),
      retryDelay = retryDelay
    )
    val runtime = AgentRuntimeV2(ctx, assigner, executor, history, datasets, supervisor)
    return runtime to ctx
  }
}
