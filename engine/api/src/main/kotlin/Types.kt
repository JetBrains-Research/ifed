package org.jetbrains.ifed.engine.api

enum class

ExecutionEngineType {
  UNKNOWN,
  TFF,
  KOTLIN,
}

data class ComputationEngine(
  val type: ExecutionEngineType = ExecutionEngineType.UNKNOWN,
)
