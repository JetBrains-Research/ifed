package org.jetbrains.ifed.engine.api.common

enum class ExecutionEngineType {
  UNKNOWN,
  KOTLIN,
  PYTORCH,
}

data class ComputationEngine(
  val type: ExecutionEngineType = ExecutionEngineType.UNKNOWN,
  // What the plan was compiled against, in the shape the executor reports for this engine
  // (see Catalog.dependencies). Empty means the engine declares nothing to match, or the
  // client predates the contract.
  val runtime: Map<String, String> = emptyMap(),
)
