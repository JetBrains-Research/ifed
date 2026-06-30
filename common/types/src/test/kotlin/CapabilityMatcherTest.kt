package org.jetbrains.ifed.common.types

import org.jetbrains.ifed.engine.api.common.ExecutionEngineType
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

private fun caps(
  cpuCount: Int = 1,
  memoryMb: Int = 512,
  diskAvailableMb: Long? = 1000,
  gpu: Boolean = false,
  gpuName: String? = null,
  gpuMemoryMb: Long? = null,
  pytorch: Boolean = false,
  os: String = "linux",
  arch: String = "amd64",
  kotlin: Boolean = true,
  sandboxHeapMb: Int? = null,
  pytorchBridge: String? = null,
) = Capabilities(
  system = SystemCapabilities(os, arch),
  hardware = HardwareCapabilities(cpuCount, memoryMb, diskAvailableMb, gpu, gpuName, null, gpuMemoryMb, sandboxHeapMb),
  engine = EngineCapabilities(kotlin, pytorch, pytorchBridge),
)

private fun req(
  cpuCount: Int? = null,
  memoryMb: Int? = null,
  diskAvailableMb: Long? = null,
  gpu: Boolean? = null,
  gpuName: List<String>? = null,
  gpuMemoryMb: Long? = null,
  os: List<String>? = null,
  arch: List<String>? = null,
  sandboxHeapMb: Int? = null,
  engineVersion: List<String>? = null,
  runtimeVersion: String? = null,
) = Requirements(
  cpuCount = cpuCount,
  memoryMb = memoryMb,
  diskAvailableMb = diskAvailableMb,
  gpu = gpu,
  gpuMemoryMb = gpuMemoryMb,
  sandboxHeapMb = sandboxHeapMb,
  os = os,
  arch = arch,
  gpuName = gpuName,
  runtimeVersion = runtimeVersion,
  engineVersion = engineVersion,
)

class CapabilityMatcherTest {

  // ── String (EQ) ───────────────────────────────────────────────────────────

  @Test
  fun `os matches when equal`() {
    assertTrue(CapabilityMatcher.matches(caps(os = "linux"), req(os = listOf("linux"))))
  }

  @Test
  fun `os does not match when different`() {
    assertFalse(CapabilityMatcher.matches(caps(os = "windows"), req(os = listOf("linux"))))
  }

  @Test
  fun `os match is case-sensitive`() {
    assertFalse(CapabilityMatcher.matches(caps(os = "Linux"), req(os = listOf("linux"))))
  }

  @Test
  fun `arch matches when equal`() {
    assertTrue(CapabilityMatcher.matches(caps(arch = "aarch64"), req(arch = listOf("aarch64"))))
  }

  @Test
  fun `gpuName matches when equal`() {
    assertTrue(CapabilityMatcher.matches(caps(gpuName = "RTX 3090"), req(gpuName = listOf("RTX 3090"))))
  }

  @Test
  fun `gpuName does not match when null`() {
    assertFalse(CapabilityMatcher.matches(caps(gpuName = null), req(gpuName = listOf("RTX 3090"))))
  }

  // ── Numeric (GTE) ─────────────────────────────────────────────────────────

  @Test
  fun `cpuCount matches when equal to threshold`() {
    assertTrue(CapabilityMatcher.matches(caps(cpuCount = 4), req(cpuCount = 4)))
  }

  @Test
  fun `cpuCount matches when exceeds threshold`() {
    assertTrue(CapabilityMatcher.matches(caps(cpuCount = 8), req(cpuCount = 4)))
  }

  @Test
  fun `cpuCount does not match when below threshold`() {
    assertFalse(CapabilityMatcher.matches(caps(cpuCount = 2), req(cpuCount = 4)))
  }

  @Test
  fun `memoryMb matches when sufficient`() {
    assertTrue(CapabilityMatcher.matches(caps(memoryMb = 8192), req(memoryMb = 4096)))
  }

  @Test
  fun `memoryMb does not match when insufficient`() {
    assertFalse(CapabilityMatcher.matches(caps(memoryMb = 2048), req(memoryMb = 4096)))
  }

  @Test
  fun `diskAvailableMb matches when sufficient`() {
    assertTrue(CapabilityMatcher.matches(caps(diskAvailableMb = 5000), req(diskAvailableMb = 4000)))
  }

  @Test
  fun `diskAvailableMb does not match when null`() {
    assertFalse(CapabilityMatcher.matches(caps(diskAvailableMb = null), req(diskAvailableMb = 4000)))
  }

  @Test
  fun `gpuMemoryMb matches when sufficient`() {
    assertTrue(CapabilityMatcher.matches(caps(gpuMemoryMb = 8192), req(gpuMemoryMb = 4096)))
  }

  @Test
  fun `gpuMemoryMb does not match when null`() {
    assertFalse(CapabilityMatcher.matches(caps(gpuMemoryMb = null), req(gpuMemoryMb = 4096)))
  }

  // ── Boolean (presence) ────────────────────────────────────────────────────

  @Test
  fun `gpu requirement satisfied when gpu is true`() {
    assertTrue(CapabilityMatcher.matches(caps(gpu = true), req(gpu = true)))
  }

  @Test
  fun `gpu requirement not satisfied when gpu is false`() {
    assertFalse(CapabilityMatcher.matches(caps(gpu = false), req(gpu = true)))
  }

  // ── Multiple requirements ─────────────────────────────────────────────────

  @Test
  fun `all requirements satisfied`() {
    assertTrue(CapabilityMatcher.matches(
      caps(os = "linux", cpuCount = 8, memoryMb = 16384),
      req(os = listOf("linux"), cpuCount = 4, memoryMb = 8192),
    ))
  }

  @Test
  fun `one requirement not satisfied fails the match`() {
    assertFalse(CapabilityMatcher.matches(
      caps(os = "linux", cpuCount = 2),
      req(os = listOf("linux"), cpuCount = 4),
    ))
  }

  // ── Empty requirements ────────────────────────────────────────────────────

  @Test
  fun `empty requirements match any capabilities`() {
    assertTrue(CapabilityMatcher.matches(caps(), req()))
  }

  // ── Null fields in requirements are ignored ───────────────────────────────

  @Test
  fun `null requirement fields are not checked`() {
    assertTrue(CapabilityMatcher.matches(caps(cpuCount = 1, memoryMb = 256), req(os = listOf("linux"))))
  }

  // ── String any-of matching ──────────────────────────────────────────────

  @Test
  fun `os matches any of the required values`() {
    assertTrue(CapabilityMatcher.matches(caps(os = "mac os x"), req(os = listOf("linux", "mac os x"))))
  }

  @Test
  fun `os does not match when not in the required list`() {
    assertFalse(CapabilityMatcher.matches(caps(os = "windows"), req(os = listOf("linux", "mac os x"))))
  }

  @Test
  fun `arch matches any of the required values`() {
    assertTrue(CapabilityMatcher.matches(caps(arch = "aarch64"), req(arch = listOf("amd64", "aarch64"))))
  }

  // ── Task engine type: hard match against agent engine capabilities ────────

  @Test
  fun `pytorch task does not match agent without pytorch capability`() {
    assertFalse(CapabilityMatcher.matches(caps(pytorch = false), req(), ExecutionEngineType.PYTORCH))
  }

  @Test
  fun `pytorch task matches agent with pytorch capability`() {
    assertTrue(CapabilityMatcher.matches(caps(pytorch = true), req(), ExecutionEngineType.PYTORCH))
  }

  @Test
  fun `kotlin task does not match agent without kotlin capability`() {
    assertFalse(CapabilityMatcher.matches(caps(kotlin = false), req(), ExecutionEngineType.KOTLIN))
  }

  @Test
  fun `kotlin task matches agent with kotlin capability`() {
    assertTrue(CapabilityMatcher.matches(caps(kotlin = true), req(), ExecutionEngineType.KOTLIN))
  }

  @Test
  fun `null engine type leaves engine unchecked`() {
    // Backwards-compatible default — callers that don't know the task engine
    // get the pre-fix matcher behavior.
    assertTrue(CapabilityMatcher.matches(caps(pytorch = false, kotlin = false), req(), null))
  }

  @Test
  fun `tff and unknown engine types do not enforce a capability check today`() {
    // TFF is not yet wired through the agent capabilities; UNKNOWN is the default.
    // Either should match regardless of agent's kotlin/pytorch flags.
    assertTrue(CapabilityMatcher.matches(caps(pytorch = false, kotlin = false), req(), ExecutionEngineType.TFF))
    assertTrue(CapabilityMatcher.matches(caps(pytorch = false, kotlin = false), req(), ExecutionEngineType.UNKNOWN))
  }

  // ── engineVersion set membership ──────────────────────────────────────────

  @Test
  fun `engineVersion single element matches when agent pytorchBridge equals the element`() {
    assertTrue(CapabilityMatcher.matches(
      caps(pytorchBridge = "9f3a1c"),
      req(engineVersion = listOf("9f3a1c")),
    ))
  }

  @Test
  fun `engineVersion multi-element set matches when agent pytorchBridge is a member`() {
    assertTrue(CapabilityMatcher.matches(
      caps(pytorchBridge = "aabbcc"),
      req(engineVersion = listOf("9f3a1c", "aabbcc")),
    ))
  }

  @Test
  fun `engineVersion rejects when agent pytorchBridge is not in set`() {
    assertFalse(CapabilityMatcher.matches(
      caps(pytorchBridge = "deadbeef"),
      req(engineVersion = listOf("9f3a1c", "aabbcc")),
    ))
  }

  @Test
  fun `engineVersion rejects when agent pytorchBridge is null and set is required`() {
    assertFalse(CapabilityMatcher.matches(
      caps(pytorchBridge = null),
      req(engineVersion = listOf("9f3a1c")),
    ))
  }

  @Test
  fun `null engineVersion is unconstrained and matches any agent pytorchBridge`() {
    assertTrue(CapabilityMatcher.matches(
      caps(pytorchBridge = "any-bridge-id"),
      req(engineVersion = null),
    ))
  }

  @Test
  fun `null engineVersion also matches agent with null pytorchBridge`() {
    assertTrue(CapabilityMatcher.matches(
      caps(pytorchBridge = null),
      req(engineVersion = null),
    ))
  }

  @Test
  fun `engineVersion set membership is case-sensitive`() {
    assertFalse(CapabilityMatcher.matches(
      caps(pytorchBridge = "9F3A1C"),
      req(engineVersion = listOf("9f3a1c")),
    ))
  }
}
