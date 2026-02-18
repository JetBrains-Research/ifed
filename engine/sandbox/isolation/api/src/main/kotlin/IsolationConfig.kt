package org.jetbrains.ifed.engine.sandbox.isolation.api

import java.nio.file.Path

data class IsolationConfig(
  val memoryLimitMb: Int,
  val cpuLimit: Int,
  val readablePaths: List<Path> = emptyList(),
  val writablePaths: List<Path> = emptyList(),
  val executablePaths: List<Path> = emptyList(),
)
