package org.jetbrains.ifed.engine.factory.inproc.server

import org.jetbrains.ifed.engine.api.common.ExecutionEngineType
import org.jetbrains.ifed.engine.api.server.ServerEngine
import org.jetbrains.ifed.engine.api.server.ServerEngineFactory
import org.jetbrains.ifed.engine.kotlin.server.KotlinServerEngine
import org.jetbrains.ifed.engine.pytorch.server.PytorchServerBridge
import org.jetbrains.ifed.engine.pytorch.server.PytorchServerEngine
import org.jetbrains.ifed.engine.tff.server.TffServerEngine
import java.nio.file.Path

data class InprocServerEngineConfig(
  val batchSize: Int = 1,
  val pytorchVenvPath: Path? = null,
)

class InprocServerEngineFactory(ctx: InprocServerEngineConfig) : ServerEngineFactory {
  private val tffEngine = TffServerEngine(ctx.batchSize)
  private val kotlinEngine = KotlinServerEngine()
  private val pytorchEngine = ctx.pytorchVenvPath?.let { PytorchServerEngine(it) }

  override fun create(type: ExecutionEngineType): ServerEngine = when (type) {
    ExecutionEngineType.TFF -> tffEngine
    ExecutionEngineType.KOTLIN -> kotlinEngine
    ExecutionEngineType.PYTORCH -> pytorchEngine
      ?: throw IllegalStateException("PyTorch engine not available: venv path not configured")

    else -> throw IllegalArgumentException("Unknown execution engine type: $type")
  }

  override suspend fun start() {
    if (pytorchEngine != null) {
      PytorchServerBridge.setup()
    }
  }

  override fun close() {}
}
