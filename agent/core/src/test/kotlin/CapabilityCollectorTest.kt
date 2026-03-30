package org.jetbrains.ifed.agent.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

class CapabilityCollectorTest {

  @TempDir
  lateinit var tmpDir: Path

  @Test
  fun `system os is normalized and non-blank`() {
    val sys = CapabilityCollector.collectSystem()
    assertTrue(sys.os!!.isNotBlank())
    assertEquals(sys.os!!.lowercase(), sys.os)
  }

  @Test
  fun `system arch is non-blank`() {
    val sys = CapabilityCollector.collectSystem()
    assertTrue(sys.arch!!.isNotBlank())
  }

  @Test
  fun `hardware cpuCount equals the provided cpu limit`() {
    val hw = CapabilityCollector.collectHardware(512, 2, tmpDir)
    assertEquals(2, hw.cpuCount)
  }

  @Test
  fun `hardware memoryMb equals the provided memory limit`() {
    val hw = CapabilityCollector.collectHardware(512, 2, tmpDir)
    assertEquals(512, hw.memoryMb)
  }

  @Test
  fun `hardware diskAvailableMb is non-negative`() {
    val hw = CapabilityCollector.collectHardware(512, 2, tmpDir)
    assertNotNull(hw.diskAvailableMb)
    assertTrue(hw.diskAvailableMb!! >= 0)
  }

  @Test
  fun `hardware gpu is detected`() {
    val hw = CapabilityCollector.collectHardware(512, 2, tmpDir)
    assertNotNull(hw.gpu)
  }
}
