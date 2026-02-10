package org.jetbrains.ifed.executor.core

import org.jetbrains.ifed.engine.api.ExecutionEngineType
import org.jetbrains.ifed.engine.serverSide.kotlin.KotlinServerEngine
import org.jetbrains.ifed.engine.serverSide.tff.TffServerEngine
import java.nio.file.Path

data class ServerEngineContext(
  val tmpDir: Path,
  val batchSize: Int = 1,
)

class ServerEngineFactory(ctx: ServerEngineContext) {
  private val tffEngine = TffServerEngine(ctx.batchSize)
  private val kotlinEngine = KotlinServerEngine()

  fun create(type: ExecutionEngineType) = when (type) {
    ExecutionEngineType.TFF -> tffEngine
    ExecutionEngineType.KOTLIN -> kotlinEngine
    else -> throw IllegalArgumentException("Unknown execution engine type: $type")
  }
}
