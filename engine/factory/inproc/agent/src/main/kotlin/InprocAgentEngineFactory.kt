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
  /**
   * Optional agent-local directory used by [PytorchAgentEngine] to persist
   * `preprocess()` output across iterations when a plan opts in via
   * `preprocess_cache=true`. When `null`, plans with caching enabled fail loudly.
   */
  private val preprocCacheDir: Path? = null,
) : AgentEngineFactory {
  var pytorchBridge: LibtorchBridge? = null
    private set
  private var pytorchInitError: String? = null

  override suspend fun start() {
    if (!bridgeDir.exists()) {
      pytorchInitError = "bridge directory not found: $bridgeDir"
      return
    }
    try {
      pytorchBridge = LibtorchBridge.create(bridgeDir)
    } catch (e: Throwable) {
      pytorchInitError = e.message ?: e.toString()
    }
  }

  override fun create(type: ExecutionEngineType) = when (type) {
    ExecutionEngineType.KOTLIN -> KotlinAgentEngine(datasets)
    ExecutionEngineType.PYTORCH -> pytorchBridge?.let { PytorchAgentEngine(datasets, it, preprocCacheDir) }
      ?: throw IllegalStateException("PyTorch engine not available: ${pytorchInitError ?: "bridge not initialized"}")

    else -> throw IllegalArgumentException("Unknown execution engine type: $type")
  }

  override fun close() {}
}
