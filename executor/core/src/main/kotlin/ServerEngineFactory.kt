package org.jetbrains.ifed.executor.core

import org.jetbrains.ifed.engine.api.ExecutionEngineType
import org.jetbrains.ifed.engine.json.JsonServerEngine
import org.jetbrains.ifed.engine.kotlin.KotlinServerEngine
import org.jetbrains.ifed.engine.tff.server.TffServerEngine
import java.nio.file.Path

data class ServerEngineContext(
  val tmpDir: Path,
  val artifactStorageMirror: String? = null,
  val batchSize: Int = 1,
)

class ServerEngineFactory(ctx: ServerEngineContext) {
  private val jsonEngine = JsonServerEngine()
  private val tffEngine = TffServerEngine(ctx.batchSize)
  private val kotlinEngine = KotlinServerEngine()

  fun create(type: ExecutionEngineType) = when (type) {
    ExecutionEngineType.JSON -> jsonEngine
    ExecutionEngineType.TFF -> tffEngine
    ExecutionEngineType.KOTLIN -> kotlinEngine
    else -> throw IllegalArgumentException("Unknown execution engine type: $type")
  }
}
