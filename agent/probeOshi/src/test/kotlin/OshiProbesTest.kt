package org.jetbrains.ifed.agent.probeOshi

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertTrue

// These exercise the real oshi/JNA link, which is the point: a build where it cannot load should fail here
// rather than silently degrade every hive agent to no-op scheduling.
class OshiProbesTest {

  @Test
  fun `cpu counters advance and stay non-negative`() {
    val stats = OshiCpuStatsSource()
    val (busy, idle) = stats.getTotalBusyAndIdleCount()
    assertTrue(busy >= 0, "busy ticks were $busy")
    assertTrue(idle >= 0, "idle ticks were $idle")

    // burn a little CPU so the counters have something to move
    var spin = 0L
    val until = System.nanoTime() + 50_000_000L
    while (System.nanoTime() < until) spin++
    assertTrue(spin > 0)

    val (laterBusy, laterIdle) = stats.getTotalBusyAndIdleCount()
    assertTrue(laterBusy >= busy, "busy went backwards: $busy -> $laterBusy")
    assertTrue(laterIdle >= idle, "idle went backwards: $idle -> $laterIdle")
  }

  @Test
  fun `own process reports cpu time`() {
    val used = OshiCpuStatsSource().getProcessBusyCount(ProcessHandle.current().pid())
    assertTrue(used >= 0, "process cpu time was $used")
  }

  @Test
  fun `a dead pid reports zero rather than throwing`() {
    // -1 can never be a live pid, so this covers the getProcess() == null branch
    assertTrue(OshiCpuStatsSource().getProcessBusyCount(-1L) == 0L)
  }

  // No assertion on presence: CI containers expose no adapter, and absence is a valid answer.
  @Test
  fun `gpu probe returns a consistent record or nothing`() {
    val gpu = OshiHardwareProbe().gpu()
    if (gpu != null) assertTrue((gpu.memoryMb ?: 0) >= 0, "vram was ${gpu.memoryMb}")
  }

  @Test
  fun `describe names the oshi copy that linked`() {
    val described = OshiHardwareProbe().describe()
    assertContains(described, "oshi definedBy=")
    assertContains(described, "copies=")
    assertContains(described, "jna=")
    // both probes report the same provenance, since they share one oshi
    assertTrue(OshiCpuStatsSource().describe() == described)
  }
}
