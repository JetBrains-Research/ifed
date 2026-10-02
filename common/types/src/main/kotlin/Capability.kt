package org.jetbrains.ifed.common.types

import com.fasterxml.jackson.annotation.JsonAlias
import com.fasterxml.jackson.annotation.JsonFormat
import org.jetbrains.ifed.common.std.NoArg

@NoArg
data class SystemCapabilities(
  val os: String? = null,
  val arch: String? = null,
  val libc: String? = null,
)

@NoArg
data class HardwareCapabilities(
  val cpuCount: Int? = null,
  val memoryMb: Int? = null,
  val diskAvailableMb: Long? = null,
  val gpu: Boolean? = null,
  val gpuName: String? = null,
  val gpuDevice: String? = null,
  val gpuMemoryMb: Long? = null,
  val sandboxHeapMb: Int? = null,
  val sandboxMemoryLimitMb: Int? = null,
  val sandboxDirectMemoryMb: Int? = null,
  val sandboxMaterializationMb: Int? = null,
  val sandboxMemoryLimitEnforced: Boolean? = null,
)

@NoArg
data class EngineCapabilities(
  val kotlin: Boolean? = null,
  val pytorch: Boolean? = null,
  // The published ifed-agent-abi version. Agents predating the rename report a bridge hash
  // under the old name; accept it so the value shows up as itself instead of vanishing.
  @field:JsonAlias("pytorchBridge")
  val pytorchAbi: String? = null,
)

@NoArg
data class Capabilities(
  val system: SystemCapabilities = SystemCapabilities(),
  val hardware: HardwareCapabilities = HardwareCapabilities(),
  val engine: EngineCapabilities = EngineCapabilities(),
)

@NoArg
data class Requirements(
  val cpuCount: Int? = null,
  val memoryMb: Int? = null,
  val diskAvailableMb: Long? = null,
  val gpu: Boolean? = null,
  val gpuMemoryMb: Long? = null,
  val sandboxHeapMb: Int? = null,

  @field:JsonFormat(with = [JsonFormat.Feature.ACCEPT_SINGLE_VALUE_AS_ARRAY])
  val os: List<String>? = null,

  @field:JsonFormat(with = [JsonFormat.Feature.ACCEPT_SINGLE_VALUE_AS_ARRAY])
  val arch: List<String>? = null,

  @field:JsonFormat(with = [JsonFormat.Feature.ACCEPT_SINGLE_VALUE_AS_ARRAY])
  val gpuName: List<String>? = null,

  val gpuDevice: String? = null,

  // raw VersionRange spec for the IFED agent runtime version (agent/VERSION)
  val runtimeVersion: String? = null,

  // pytorch bridge id set; agent's reported bridge must be a member
  @field:JsonFormat(with = [JsonFormat.Feature.ACCEPT_SINGLE_VALUE_AS_ARRAY])
  val engineVersion: List<String>? = null,
)
