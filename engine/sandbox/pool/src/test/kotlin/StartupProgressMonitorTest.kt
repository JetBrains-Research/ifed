package org.jetbrains.ifed.engine.sandbox.pool

import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.time.Duration
import java.lang.reflect.Proxy
import java.util.Optional
import kotlinx.coroutines.CancellationException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class StartupProgressMonitorTest {

  private val stall = Duration.ofSeconds(30)
  private val cap = Duration.ofMinutes(5)
  private fun secs(s: Long) = s * 1_000_000_000L

  @Test
  fun `OS telemetry errors are unavailable samples and later polling recovers`() {
    var failure: RuntimeException? = null
    val info = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(ProcessHandle.Info::class.java)) { _, method, _ ->
      check(method.name == "totalCpuDuration")
      Optional.of(Duration.ofNanos(123))
    } as ProcessHandle.Info
    val process = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(ProcessHandle::class.java)) { _, method, _ ->
      check(method.name == "info")
      failure?.let { throw it }
      info
    } as ProcessHandle
    for (error in listOf(RuntimeException("Input/output error"), SecurityException(), UnsupportedOperationException())) {
      failure = error
      assertNull(cpuNanosOf(process))
    }
    failure = null
    assertEquals(123L, cpuNanosOf(process))
    failure = CancellationException("cancelled")
    assertFailsWith<CancellationException> { cpuNanosOf(process) }
  }

  @Test
  fun `unavailable samples do not extend the stall deadline`() {
    val m = StartupProgressMonitor(stall, cap, startNanos = 0)
    assertNull(m.poll(0, Duration.ZERO, cpuNanos = 100, outputNanos = 0))
    assertNull(m.poll(secs(20), Duration.ofSeconds(20), cpuNanos = null, outputNanos = 0))
    assertNotNull(m.poll(secs(31), Duration.ofSeconds(31), cpuNanos = null, outputNanos = 0))
  }

  @Test
  fun `CPU progress resumes after unavailable samples`() {
    val m = StartupProgressMonitor(stall, cap, startNanos = 0)
    assertNull(m.poll(0, Duration.ZERO, cpuNanos = 100, outputNanos = 0))
    assertNull(m.poll(secs(20), Duration.ofSeconds(20), cpuNanos = null, outputNanos = 0))
    assertNull(m.poll(secs(25), Duration.ofSeconds(25), cpuNanos = 200, outputNanos = 0))
    assertNull(m.poll(secs(50), Duration.ofSeconds(50), cpuNanos = null, outputNanos = 0))
  }

  @Test
  fun `output progress with unavailable CPU telemetry still respects the absolute cap`() {
    val m = StartupProgressMonitor(stall, cap, startNanos = 0)
    for (t in 20L..300L step 20) {
      assertNull(m.poll(secs(t), Duration.ofSeconds(t), cpuNanos = null, outputNanos = secs(t)))
    }
    assertNotNull(m.poll(secs(320), Duration.ofSeconds(320), cpuNanos = null, outputNanos = secs(320)))
  }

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
