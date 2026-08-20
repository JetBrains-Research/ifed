package org.jetbrains.ifed.agent.core

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.ifed.agent.api.CpuStatsSource
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import kotlin.time.Duration.Companion.milliseconds

// Real delays: the detector samples on Dispatchers.IO, so a virtual-time test scope would not drive it.
@Timeout(30)
class SystemLoadDetectorTest {

  private val poll = 5.milliseconds

  private fun config(idleThreshold: Float = 25f, busyThreshold: Float = 25f, polls: Int = 3) =
    CpuAwareSystemLoadDetectorConfig(
      idleProfile = LoadProfile(idleThreshold, poll * polls, poll),
      busyProfile = LoadProfile(busyThreshold, poll * polls, poll),
    )

  @Test
  fun `low load wait returns once the system stays below the threshold`() = runBlocking {
    val stats = ScriptedCpuStats(busyPercPerSample = listOf(10))
    val detector = CpuAwareSystemLoadDetector(config(), WorkloadPidCollector(), stats)

    detector.waitForLowLoad()

    // baseline read plus one read per elapsed poll interval
    assertTrue(stats.reads >= 4, "expected at least 4 samples, got ${stats.reads}")
  }

  @Test
  fun `a load spike resets the accumulated idle period`() = runBlocking {
    val stats = ScriptedCpuStats(busyPercPerSample = listOf(10, 10, 90, 10, 10, 10))
    val detector = CpuAwareSystemLoadDetector(config(), WorkloadPidCollector(), stats)

    detector.waitForLowLoad()

    // 2 idle polls, then the spike drops the accumulated period back to zero, so 3 more are needed
    assertTrue(stats.reads >= 7, "expected the spike to reset the idle period, got ${stats.reads} samples")
  }

  @Test
  fun `high load wait returns once the system stays above the threshold`() = runBlocking {
    val stats = ScriptedCpuStats(busyPercPerSample = listOf(90))
    val detector = CpuAwareSystemLoadDetector(config(), WorkloadPidCollector(), stats)

    detector.waitForHighLoad()

    assertTrue(stats.reads >= 4, "expected at least 4 samples, got ${stats.reads}")
  }

  @Test
  fun `cpu burned by the agent's own workers does not count as load`() = runBlocking {
    val stats = ScriptedCpuStats(busyPercPerSample = listOf(90), workloadPercPerSample = listOf(80))
    val pids = WorkloadPidCollector().also { it.addPid(4242) }

    // 90% busy of which 80% is ours -> 10% user load, below the 25% idle threshold
    CpuAwareSystemLoadDetector(config(), pids, stats).waitForLowLoad()

    // the same load with no worker pid registered reads as 90% busy, so the idle wait never completes
    val unattributed = ScriptedCpuStats(busyPercPerSample = listOf(90), workloadPercPerSample = listOf(80))
    val blocked = withTimeoutOrNull(poll * 10) {
      CpuAwareSystemLoadDetector(config(), WorkloadPidCollector(), unattributed).waitForLowLoad()
    }
    assertNull(blocked, "the idle wait must not complete while the system is busy")
  }

  @Test
  fun `createOrNull yields a detector when the counters work`() {
    assertNotNull(CpuAwareSystemLoadDetector.createOrNull(config(), WorkloadPidCollector(), ScriptedCpuStats()))
  }

  @Test
  fun `createOrNull yields null when the counters are unavailable`() {
    val unavailable = ScriptedCpuStats(failAtRead = 0)
    assertNull(CpuAwareSystemLoadDetector.createOrNull(config(), WorkloadPidCollector(), unavailable))
  }

  @Test
  fun `a sampling failure mid-run degrades the detector to a no-op`() = runBlocking {
    // busy enough that a working detector would keep waiting instead of reporting idle
    val stats = ScriptedCpuStats(busyPercPerSample = listOf(90), failAtRead = 2)
    val detector = CpuAwareSystemLoadDetector(config(), WorkloadPidCollector(), stats)

    detector.waitForLowLoad()

    val spike = withTimeoutOrNull(poll * 10) { detector.waitForHighLoad() }
    assertNull(spike, "a degraded detector must never report high load")
  }
}

/**
 * Deterministic [CpuStatsSource]: every read advances the counters by one sample worth of a single core
 * (100 ms of capacity) split according to the scripted percentages, so the observed load does not depend on
 * how long the poll actually took. The last scripted entry repeats.
 */
private class ScriptedCpuStats(
  private val busyPercPerSample: List<Int> = listOf(0),
  private val workloadPercPerSample: List<Int> = listOf(0),
  private val failAtRead: Int = Int.MAX_VALUE,
) : CpuStatsSource {
  @Volatile
  var reads = 0
    private set

  private var busy = 0L
  private var idle = 0L
  private var workload = 0L

  override fun getTotalBusyAndIdleCount(): Pair<Long, Long> {
    if (reads >= failAtRead) throw UnsatisfiedLinkError("Unable to locate JNA native support library")
    // the first read is the baseline: no interval has elapsed yet
    if (reads > 0) {
      val busyPerc = busyPercPerSample.entryFor(reads - 1)
      busy += busyPerc
      idle += 100 - busyPerc
      workload += workloadPercPerSample.entryFor(reads - 1)
    }
    reads++
    return busy to idle
  }

  override fun getProcessBusyCount(pid: Long): Long = workload

  private fun List<Int>.entryFor(sample: Int): Int = getOrElse(sample) { last() }
}
