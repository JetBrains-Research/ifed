package org.jetbrains.ifed.engine.sandbox.pool

import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.time.Duration

class StartupProgressMonitorTest {

  private val stall = Duration.ofSeconds(30)
  private val cap = Duration.ofMinutes(5)
  private fun secs(s: Long) = s * 1_000_000_000L

  @Test
  fun `fails after no cpu and no output progress for the stall window`() {
    val m = StartupProgressMonitor(stall, cap, startNanos = 0)
    assertNull(m.poll(secs(0), Duration.ZERO, cpuNanos = 100, outputNanos = 0))
    assertNull(m.poll(secs(10), Duration.ofSeconds(10), cpuNanos = 100, outputNanos = 0))
    val reason = m.poll(secs(31), Duration.ofSeconds(31), cpuNanos = 100, outputNanos = 0)
    assertNotNull(reason) // stalled: cpu flat, no output
  }

  @Test
  fun `keeps waiting while cpu time advances, even past the stall window`() {
    val m = StartupProgressMonitor(stall, cap, startNanos = 0)
    assertNull(m.poll(secs(10), Duration.ofSeconds(10), cpuNanos = 100, outputNanos = 0))
    assertNull(m.poll(secs(40), Duration.ofSeconds(40), cpuNanos = 200, outputNanos = 0))
    assertNull(m.poll(secs(80), Duration.ofSeconds(80), cpuNanos = 300, outputNanos = 0))
  }

  @Test
  fun `keeps waiting on output progress when cpu time is unavailable`() {
    val m = StartupProgressMonitor(stall, cap, startNanos = 0)
    assertNull(m.poll(secs(10), Duration.ofSeconds(10), cpuNanos = null, outputNanos = secs(5)))
    assertNull(m.poll(secs(45), Duration.ofSeconds(45), cpuNanos = null, outputNanos = secs(40)))
  }

  @Test
  fun `fails at the absolute cap even while still progressing`() {
    val m = StartupProgressMonitor(stall, cap, startNanos = 0)
    // CPU advances within every stall window, so only the absolute cap can end the wait.
    var t = 20L
    while (t <= 300) {
      assertNull(m.poll(secs(t), Duration.ofSeconds(t), cpuNanos = t, outputNanos = 0))
      t += 20
    }
    val reason = m.poll(secs(320), Duration.ofSeconds(320), cpuNanos = 320, outputNanos = 0)
    assertNotNull(reason) // exceeded the 5-minute backstop
  }
}
