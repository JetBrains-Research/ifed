package org.jetbrains.ifed.engine.sandbox.isolation.factory

import java.nio.file.Path

data class IsolationConfig(
  val memoryLimit: String,
  val cpuLimit: Int,
  val readablePaths: List<Path>,
)
