package org.jetbrains.ifed.engine.sandbox.isolation.api

import java.nio.file.Path

data class IsolationConfig(
  val memoryLimitMb: Int,
  val cpuLimit: Int,
  val readablePaths: List<Path> = emptyList(),
  val writablePaths: List<Path> = emptyList(),
  val executablePaths: List<Path> = emptyList(),
  val pidsLimit: Int = 0,
) {
  init {
    require(memoryLimitMb > 0) { "memoryLimitMb must be positive: $memoryLimitMb" }
    require(cpuLimit > 0) { "cpuLimit must be positive: $cpuLimit" }
    require(pidsLimit >= 0) { "pidsLimit must be non-negative: $pidsLimit" }
  }
}
