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
      require(ctx.datasets.isNotEmpty() || config.builders.isNotEmpty()) { "No datasets or builders provided" }

      // Materialize datasets — physical or builder-transformed
      val datasetPaths = mutableMapOf<String, Path>()
      for ((dsName, schema) in config.datasets) {
        val datasetOutputPath = plan.modelPtPath.parent.resolve("dataset_$dsName.safetensors")
        val builderDesc = config.builders[dsName]

        if (builderDesc != null) {
          val builderPt = plan.builderPts[dsName]
            ?: error("Builder .pt not found in plan for dataset '$dsName'")
          val baseDs = builderDesc.baseDataset
          if (baseDs != null) {
            // Builder with base dataset: materialize base to arrays, then run builder
            val baseVersions = ctx.datasets[baseDs]
              ?: error("Base dataset '$baseDs' not found in FederateContext")
            val readers = baseVersions.map { datasets.openToRead(DatasetIdentity(baseDs, it)) }
            val baseSchema = config.datasets[baseDs] ?: schema
            CompositeDatasetReader(readers).use { reader ->
              val basePath = plan.modelPtPath.parent.resolve("base_$dsName.safetensors")
              DatasetMaterializer.materialize(reader, baseSchema, basePath)
              bridge.runBuilderFromFile(builderPt.toString(), basePath.toString(), datasetOutputPath.toString())
            }
          } else {
            // Generator builder: no base data
            bridge.runBuilderFromFile(builderPt.toString(), "", datasetOutputPath.toString())
          }
        } else {
          // Physical dataset: materialize to file
          val versions = ctx.datasets[dsName]
            ?: error("Dataset '$dsName' not found in FederateContext")
          val readers = versions.map { datasets.openToRead(DatasetIdentity(dsName, it)) }
          CompositeDatasetReader(readers).use { DatasetMaterializer.materialize(it, schema, datasetOutputPath) }
        }
        datasetPaths[dsName] = datasetOutputPath
      }

      require(datasetPaths.size == 1) { "Expected exactly 1 dataset, got ${datasetPaths.size}: ${datasetPaths.keys}" }
      val datasetPath = datasetPaths.values.first().toString()
      StateZip.unzipState(ctx.input).use { inputStateDir ->
        StateZip.tmpDir().use { outputStateDir ->
          bridge.train(
            modelPath = plan.modelPtPath.toString(),
            configPath = plan.configJsonPath.toString(),
            inputStatePath = "${inputStateDir.path}/tensors.safetensors",
            datasetPath = datasetPath,
            outputStatePath = "${outputStateDir.path}/tensors.safetensors",
          )
          StateZip.zipState(outputStateDir.path, ctx.output)
        }
      }
    }
  }
}
