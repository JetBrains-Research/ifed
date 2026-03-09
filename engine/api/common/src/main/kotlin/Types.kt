package org.jetbrains.ifed.engine.api.common

enum class ExecutionEngineType {
  UNKNOWN,
  TFF,
  KOTLIN,
  PYTORCH,
}

data class ComputationEngine(
  val type: ExecutionEngineType = ExecutionEngineType.UNKNOWN,
)
