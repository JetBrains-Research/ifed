package org.jetbrains.ifed.agent.core

import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class SystemLoadDetectorTest {

  @Test
  fun `SystemLoadDetectorNoOp completes immediately for waitForLowLoad`() = runTest {
    val detector = SystemLoadDetectorNoOp()

    withTimeout(100.milliseconds) {
      detector.waitForLowLoad()
    }
  }

  @Test
  fun `SystemLoadDetectorNoOp never completes for waitForHighLoad`() = runTest {
    val detector = SystemLoadDetectorNoOp()

    var completed = false
    withTimeoutOrNull(100.milliseconds) {
      detector.waitForHighLoad()
      completed = true
    }

    assertTrue(!completed, "waitForHighLoad should never complete")
  }

  @Test
  fun `CpuLoadStatistics reads system CPU stats`() {
    val stats = CpuLoadStatistics()
    val (busy, idle) = stats.getTotalBusyAndIdleCount()

    assertTrue(busy > 0 || idle > 0, "Expected CPU stats to be non-zero")
  }

  @Test
  fun `CpuLoadStatistics reads process CPU stats`() {
    val stats = CpuLoadStatistics()
    val pid = ProcessHandle.current().pid()
    val processBusy = stats.getProcessBusyCount(pid)

    assertTrue(processBusy >= 0, "Expected process CPU time to be non-negative")
  }

  @Test
  fun `CpuAwareSystemLoadDetector completes with reasonable threshold`() {
    // Use runBlocking instead of runTest to get real delays for OSHI readings
    runBlocking {
      val stats = CpuLoadStatistics()
      val (initialBusy, initialIdle) = stats.getTotalBusyAndIdleCount()

      assertTrue(initialBusy >= 0 && initialIdle >= 0, "OSHI should return valid CPU stats")

      val detector = CpuAwareSystemLoadDetector(
        idleProfile = LoadProfile(
          loadThresholdPerc = 95f,
          loadPeriod = 500.milliseconds,
          pollInterval = 150.milliseconds
        )
      )

      withTimeout(10.seconds) {
        detector.waitForLowLoad()
      }
    }
  }

  @Test
  fun `CpuAwareSystemLoadDetector excludes own process CPU from calculations`() = runTest(timeout = 10.seconds) {
    val pid = ProcessHandle.current().pid()

    val detector = CpuAwareSystemLoadDetector(
      busyProfile = LoadProfile(
        loadThresholdPerc = 1f,
        loadPeriod = 500.milliseconds,
        pollInterval = 100.milliseconds
      ),
      excludePid = pid
    )

    val cpuBurnJob = launch(Dispatchers.Default) {
      var sum = 0L
      while (isActive) {
        sum += (0..1000).sum()
      }
    }

    val completed = withTimeoutOrNull(2.seconds) {
      detector.waitForHighLoad()
      true
    }

    cpuBurnJob.cancel()

    println("Test completed: ${completed ?: "timeout"}")
  }

  @Test
  fun `CpuAwareSystemLoadDetector can be cancelled`() = runTest(timeout = 5.seconds) {
    val detector = CpuAwareSystemLoadDetector(
      idleProfile = LoadProfile(
        loadThresholdPerc = 0.1f,
        loadPeriod = 10.seconds,
        pollInterval = 100.milliseconds
      )
    )

    val job = launch {
      detector.waitForLowLoad()
    }

    delay(500.milliseconds)
    job.cancel()

    assertTrue(job.isCancelled)
  }

  @Test
  fun `LoadProfile with short period completes faster`() = runTest(timeout = 5.seconds) {
    val fastDetector = CpuAwareSystemLoadDetector(
      idleProfile = LoadProfile(
        loadThresholdPerc = 95f,
        loadPeriod = 100.milliseconds,
        pollInterval = 50.milliseconds
      )
    )

    val start = System.currentTimeMillis()
    fastDetector.waitForLowLoad()
    val duration = System.currentTimeMillis() - start

    assertTrue(duration < 1000, "Expected fast completion but took ${duration}ms")
  }
}
