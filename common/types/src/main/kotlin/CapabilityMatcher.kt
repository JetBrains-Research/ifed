package org.jetbrains.ifed.common.types

import org.jetbrains.ifed.engine.api.common.ExecutionEngineType
import org.jetbrains.ifed.population.Version
import org.jetbrains.ifed.population.VersionRange

object CapabilityMatcher {
  // engineVersion entries are VersionRange specs over the agent's engine ABI version, so a
  // task can accept a window ("2.*") rather than one exact build. Either side may be
  // something that is not a version at all - a bridge hash from an agent predating semver
  // ABI ids, or an absent value - and those compare as the plain text they are, so they
  // fall outside every range including "*" while staying selectable by name.
  private fun engineAbiMatches(advertised: String?, specs: List<String>): Boolean {
    val version = advertised?.let { runCatching { Version.parse(it) }.getOrNull() }
    return specs.any { spec ->
      val range = runCatching { VersionRange.of(spec) }.getOrNull()
      if (range != null && version != null) range.contains(version) else spec == advertised.toString()
    }
  }
  fun matches(
    capabilities: Capabilities,
    requirements: Requirements,
    engineType: ExecutionEngineType? = null,
  ): Boolean {
    val sys = capabilities.system
    val hw = capabilities.hardware
    val eng = capabilities.engine

    // Hard match on engine type: a task that runs on a specific engine must
    // only land on agents whose diagnostics reported that engine as available.
    // Without this, a hive with pytorch=false will still pick up PyTorch tasks
    // and abort them at federate-time (the 161c1c8c bridge incident).
    when (engineType) {
      ExecutionEngineType.PYTORCH -> if (eng.pytorch != true) return false
      ExecutionEngineType.KOTLIN -> if (eng.kotlin != true) return false
      ExecutionEngineType.UNKNOWN, null -> Unit
    }

    // Numeric: agent must have at least the required value (negative requirements always match)
    requirements.cpuCount?.let { req -> if (req > 0 && (hw.cpuCount ?: 0) < req) return false }
    requirements.memoryMb?.let { req -> if (req > 0 && (hw.memoryMb ?: 0) < req) return false }
    requirements.diskAvailableMb?.let { req -> if (req > 0 && (hw.diskAvailableMb ?: 0) < req) return false }
    requirements.gpuMemoryMb?.let { req -> if (req > 0 && (hw.gpuMemoryMb ?: 0) < req) return false }
    requirements.sandboxHeapMb?.let { req -> if (req > 0 && (hw.sandboxHeapMb ?: 0) < req) return false }

    // Boolean: if required true, agent must have true
    requirements.gpu?.let { if (it && hw.gpu != true) return false }

    // String list: agent's value must be in the required set
    requirements.os?.let { if (sys.os !in it) return false }
    requirements.arch?.let { if (sys.arch !in it) return false }
    requirements.gpuDevice?.let { if (hw.gpu != true || hw.gpuDevice != it) return false }
    requirements.gpuName?.let { if (hw.gpuName !in it) return false }
    requirements.engineVersion?.let { if (!engineAbiMatches(eng.pytorchAbi, it)) return false }

    return true
  }
}
