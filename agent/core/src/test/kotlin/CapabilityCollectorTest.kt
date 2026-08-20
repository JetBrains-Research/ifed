package org.jetbrains.ifed.agent.core

import org.jetbrains.ifed.agent.api.GpuInfo
import org.jetbrains.ifed.agent.api.HardwareProbe
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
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
  fun `hardware diskAvailableMb is non-negative`() {
    val hw = CapabilityCollector.collectHardware(512, 2, tmpDir, gpuProbe = null)
    assertNotNull(hw.diskAvailableMb)
    assertTrue(hw.diskAvailableMb!! >= 0)
  }

  @Test
  fun `gpu is reported from the probe`() {
    val hw = CapabilityCollector.collectHardware(512, 2, tmpDir, probe { GpuInfo("Test GPU", 2048) })
    assertEquals(true, hw.gpu)
    assertEquals("Test GPU", hw.gpuName)
    assertEquals(2048L, hw.gpuMemoryMb)
  }

  // Zero VRAM is what a probe reports when it cannot read the amount, not a card with no memory.
  @Test
  fun `zero vram is dropped`() {
    val hw = CapabilityCollector.collectHardware(512, 2, tmpDir, probe { GpuInfo("Test GPU", 0) })
    assertEquals(true, hw.gpu)
    assertNull(hw.gpuMemoryMb)
  }

  @Test
  fun `no probe means no gpu rather than a failure`() {
    val hw = CapabilityCollector.collectHardware(512, 2, tmpDir, gpuProbe = null)
    assertFalse(hw.gpu!!)
    assertNull(hw.gpuName)
    assertNull(hw.gpuMemoryMb)
  }

  // A probe whose native library cannot link raises an Error; capability collection must survive it.
  @Test
  fun `a throwing probe degrades instead of propagating`() {
    val hw = CapabilityCollector.collectHardware(512, 2, tmpDir, probe { throw UnsatisfiedLinkError("no jnidispatch") })
    assertFalse(hw.gpu!!)
    assertNull(hw.gpuName)
  }

  private fun probe(gpu: () -> GpuInfo?) = object : HardwareProbe {
    override fun gpu(): GpuInfo? = gpu()
  }
}
