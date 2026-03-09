package org.jetbrains.ifed.engine.factory.inproc.agent

import org.jetbrains.ifed.dataset.api.DatasetStorageView
import org.jetbrains.ifed.engine.api.agent.AgentEngineFactory
import org.jetbrains.ifed.engine.api.common.ExecutionEngineType
import org.jetbrains.ifed.engine.kotlin.agent.KotlinAgentEngine
import org.jetbrains.ifed.engine.pytorch.agent.LibtorchBridge
import org.jetbrains.ifed.engine.pytorch.agent.PytorchAgentEngine
import java.nio.file.Path

class InprocAgentEngineFactory(
  private val datasets: DatasetStorageView,
  private val shareDir: Path,
) : AgentEngineFactory {
  private var pytorchBridge: LibtorchBridge? = null

  override suspend fun start() {
    pytorchBridge = LibtorchBridge.create(shareDir)
  }

  override fun create(type: ExecutionEngineType) = when (type) {
    ExecutionEngineType.KOTLIN -> KotlinAgentEngine(datasets)
    ExecutionEngineType.PYTORCH -> pytorchBridge?.let { PytorchAgentEngine(datasets, it) }
      ?: throw IllegalStateException("PyTorch engine not available: bridge not initialized")

    else -> throw IllegalArgumentException("Unknown execution engine type: $type")
  }

  override fun close() {}
}
