package org.jetbrains.ifed.engine.api

enum class ExecutionEngineType {
  UNKNOWN,
  JSON,
  TFF,
  JVM,
}

data class ComputationEngine(
  val type: ExecutionEngineType = ExecutionEngineType.UNKNOWN,
)
