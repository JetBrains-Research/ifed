package org.jetbrains.ifed.engine.factory.inproc.agent

import org.jetbrains.ifed.dataset.api.DatasetStorageView
import org.jetbrains.ifed.engine.api.agent.AgentEngineFactory
import org.jetbrains.ifed.engine.api.common.ExecutionEngineType
import org.jetbrains.ifed.engine.kotlin.agent.KotlinAgentEngine
import org.jetbrains.ifed.engine.pytorch.agent.LibtorchBridge
import org.jetbrains.ifed.engine.pytorch.agent.PytorchAgentEngine
import java.nio.file.Path
import kotlin.io.path.exists

class InprocAgentEngineFactory(
  private val datasets: DatasetStorageView,
  private val bridgeDir: Path,
) : AgentEngineFactory {
  var pytorchBridge: LibtorchBridge? = null
    private set

  override suspend fun start() {
    if (bridgeDir.exists()) {
      pytorchBridge = LibtorchBridge.create(bridgeDir)
    }
  }

  override fun create(type: ExecutionEngineType) = when (type) {
    ExecutionEngineType.KOTLIN -> KotlinAgentEngine(datasets)
    ExecutionEngineType.PYTORCH -> pytorchBridge?.let { PytorchAgentEngine(datasets, it) }
      ?: throw IllegalStateException("PyTorch engine not available: bridge not initialized")

    else -> throw IllegalArgumentException("Unknown execution engine type: $type")
  }

  override fun close() {}
}
