package org.jetbrains.ifed.executor.core

import org.jetbrains.ifed.engine.api.ExecutionEngineType
import org.jetbrains.ifed.engine.json.JsonExecutionEngine
import org.jetbrains.ifed.executor.engine.tff.TffExecutionEngine
import java.nio.file.Path

data class ExecutionEngineContext(
  val artifactStorageMirror: String? = null,
  val batchSize: Int = 1,
  val tmpDir: Path = Path.of(System.getProperty("java.io.tmpdir")),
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
