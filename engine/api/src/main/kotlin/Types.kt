package org.jetbrains.ifed.engine.api

enum class ExecutionEngineType {
  UNKNOWN,
  JSON,
  TFF,
  KOTLIN,
}

data class ComputationEngine(
  val type: ExecutionEngineType = ExecutionEngineType.UNKNOWN,
)
