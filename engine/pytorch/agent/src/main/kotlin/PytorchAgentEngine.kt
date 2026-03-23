package org.jetbrains.ifed.engine.pytorch.agent

import org.jetbrains.ifed.dataset.api.DatasetIdentity
import org.jetbrains.ifed.dataset.api.DatasetStorageView
import org.jetbrains.ifed.dataset.common.CompositeDatasetReader
import org.jetbrains.ifed.engine.api.agent.AgentEngine
import org.jetbrains.ifed.engine.api.agent.FederateContext
import org.jetbrains.ifed.engine.pytorch.common.DatasetMaterializer
import org.jetbrains.ifed.engine.pytorch.common.PytorchAgentPlanBundle
import org.jetbrains.ifed.engine.pytorch.common.StateZip
import org.jetbrains.ifed.engine.pytorch.common.jsonToPlanConfig
import org.slf4j.LoggerFactory
import java.nio.file.Path

class PytorchAgentEngine(
  private val datasets: DatasetStorageView,
  private val bridge: LibtorchBridge,
) : AgentEngine {
  companion object {
    private val log = LoggerFactory.getLogger(PytorchAgentEngine::class.java)
  }

  override suspend fun federate(ctx: FederateContext) {
    log.info("PyTorch federate phase")
    PytorchAgentPlanBundle.load(Path.of(ctx.plan)).use { plan ->
      val config = jsonToPlanConfig(plan.configJson)
      require(ctx.datasets.isNotEmpty()) { "No datasets provided" }
      require(ctx.datasets.size == 1) { "Dataset must be one, got ${ctx.datasets.size}: ${ctx.datasets.keys}" }
      val (datasetName, versions) = ctx.datasets.entries.first()
      val schema = config.datasets[datasetName] ?: error("Dataset '$datasetName' not found in config")
      val datasetOutputPath = plan.modelPtPath.parent.resolve("dataset_$datasetName.safetensors")
      val readers = versions.map { datasets.openToRead(DatasetIdentity(datasetName, it)) }
      CompositeDatasetReader(readers).use { DatasetMaterializer.materialize(it, schema, datasetOutputPath) }
      StateZip.unzipState(ctx.input).use { inputStateDir ->
        StateZip.tmpDir().use { outputStateDir ->
          bridge.train(
            modelPath = plan.modelPtPath.toString(),
            configPath = plan.configJsonPath.toString(),
            inputStatePath = "${inputStateDir.path}/tensors.safetensors",
            datasetPath = datasetOutputPath.toString(),
            outputStatePath = "${outputStateDir.path}/tensors.safetensors",
          )
          StateZip.zipState(outputStateDir.path, ctx.output)
        }
      }
    }
  }
}
