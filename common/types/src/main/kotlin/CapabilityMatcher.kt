package org.jetbrains.ifed.common.types

import org.jetbrains.ifed.engine.api.common.ExecutionEngineType

object CapabilityMatcher {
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
      ExecutionEngineType.TFF, ExecutionEngineType.UNKNOWN, null -> Unit
    }

    // Numeric: agent must have at least the required value (negative requirements always match)
    requirements.cpuCount?.let { req -> if (req > 0 && (hw.cpuCount ?: 0) < req) return false }
    requirements.memoryMb?.let { req -> if (req > 0 && (hw.memoryMb ?: 0) < req) return false }
    requirements.diskAvailableMb?.let { req -> if (req > 0 && (hw.diskAvailableMb ?: 0) < req) return false }
    requirements.gpuMemoryMb?.let { req -> if (req > 0 && (hw.gpuMemoryMb ?: 0) < req) return false }
    requirements.sandboxHeapMb?.let { req -> if (req > 0 && (hw.sandboxHeapMb ?: 0) < req) return false }

    // Boolean: if required true, agent must have true
    requirements.gpu?.let { if (it && hw.gpu != true) return false }
    requirements.pytorch?.let { if (it && eng.pytorch != true) return false }
    requirements.kotlin?.let { if (it && eng.kotlin != true) return false }

    // String list: agent's value must be in the required set
    requirements.os?.let { if (sys.os !in it) return false }
    requirements.arch?.let { if (sys.arch !in it) return false }
    requirements.gpuName?.let { if (hw.gpuName !in it) return false }

    return true
  }
}
