package org.jetbrains.ifed.aggregator.core

import org.jetbrains.ifed.aggregator.engine.tff.TffExecutionEngine
import org.jetbrains.ifed.engine.api.ExecutionEngineType
import org.jetbrains.ifed.engine.json.JsonExecutionEngine

data class ExecutionEngineContext(
  val artifactStorageMirror: String? = null,
  val batchSize: Int = 1,
)

// todo: fix mess with namings: ComputationEngine vs ExecutionEngine
class ExecutionEngineFactory(ctx: ExecutionEngineContext) {
  private val jsonEngine = JsonExecutionEngine()
  private val tffEngine = TffExecutionEngine(ctx.batchSize)

  fun create(type: ExecutionEngineType) = when (type) {
    ExecutionEngineType.JSON -> jsonEngine
    ExecutionEngineType.TFF -> tffEngine
    else -> throw IllegalArgumentException("Unknown execution engine type: $type")
  }
}
