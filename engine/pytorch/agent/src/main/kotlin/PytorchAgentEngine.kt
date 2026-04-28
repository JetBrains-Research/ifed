package org.jetbrains.ifed.engine.pytorch.agent

import org.jetbrains.ifed.dataset.api.DatasetIdentity
import org.jetbrains.ifed.dataset.api.DatasetStorageView
import org.jetbrains.ifed.dataset.common.CappedDatasetReader
import org.jetbrains.ifed.dataset.common.CompositeDatasetReader
import org.jetbrains.ifed.engine.api.agent.AgentEngine
import org.jetbrains.ifed.engine.api.agent.FederateContext
import org.jetbrains.ifed.engine.pytorch.common.DatasetMaterializer
import org.jetbrains.ifed.engine.pytorch.common.PytorchAgentPlanBundle
import org.jetbrains.ifed.engine.pytorch.common.StateZip
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import kotlin.math.min

class PytorchAgentEngine(
  private val datasets: DatasetStorageView,
  private val bridge: LibtorchBridge,
) : AgentEngine {
  companion object {
    private val log = LoggerFactory.getLogger(PytorchAgentEngine::class.java)
    private val VALID_DEVICES = setOf("cpu", "cuda", "mps")
    val GENERATOR_LIMIT = System.getenv("IFED_GENERATOR_LIMIT")?.toLongOrNull() ?: 10000L
  }

  override suspend fun federate(ctx: FederateContext) {
    val device = ctx.device ?: bridge.detectDevice()
    require(device in VALID_DEVICES) { "Invalid device: '$device'. Must be one of: $VALID_DEVICES" }
    log.info("PyTorch federate phase (device={}, requested={})", device, ctx.device)
    PytorchAgentPlanBundle.load(Path.of(ctx.plan)).use { plan ->
      val config = plan.config.toPlanConfig()
      require(ctx.datasets.isNotEmpty() || config.builders.isNotEmpty()) { "No datasets or builders provided" }

      val datasetsDir = plan.modelPtPath.parent.resolve("datasets")
      Files.createDirectories(datasetsDir)
      try {
        for ((datasetName, schema) in config.datasets) {
          val datasetOutputPath = datasetsDir.resolve("$datasetName.safetensors")
          val slice = ctx.datasetSlice[datasetName]
          val builderDesc = config.builders[datasetName]
          if (builderDesc != null) {
            val builderPt = plan.builderPts[datasetName] ?: error("Builder .pt not found for dataset '$datasetName'")
            val baseDataset = builderDesc.baseDataset
            if (baseDataset != null) {
              // Transformer: materialize base, run builder record-by-record.
              // Slice is applied as a tail-cap inside the native loop via a
              // bounded ring buffer (peak memory O(slice)); no post-trim needed.
              val baseVersions = ctx.datasets[baseDataset] ?: error("Dataset '$baseDataset' not found in FederateContext")
              val baseReaders = baseVersions.map { datasets.openToRead(DatasetIdentity(baseDataset, it)) }
              val baseSchema = builderDesc.baseSchema.ifEmpty { schema }
              val basePath = plan.modelPtPath.parent.resolve("base_$datasetName.safetensors")
              val tailSize = slice?.toLong() ?: 0L
              try {
                CompositeDatasetReader(baseReaders).use { base ->
                  DatasetMaterializer.materialize(base, baseSchema, basePath)
                  bridge.runBuilderRecordByRecord(
                    builderPtPath = builderPt.toString(),
                    baseDatasetPath = basePath.toString(),
                    outputPath = datasetOutputPath.toString(),
                    generatorLimit = 0,
                    tailSize = tailSize,
                    device = device,
                  )
                }
              } finally {
                basePath.toFile().delete()
              }
            } else {
              // Generator: run builder record-by-record up to limit (slice acts
              // as a head-cap, applied natively).
              val limit = if (slice != null) min(GENERATOR_LIMIT, slice.toLong()) else GENERATOR_LIMIT
              bridge.runBuilderRecordByRecord(
                builderPtPath = builderPt.toString(),
                baseDatasetPath = "",
                outputPath = datasetOutputPath.toString(),
                generatorLimit = limit,
                tailSize = 0L,
                device = device,
              )
            }
          } else {
            // Physical dataset: materialize to file
            val versions = ctx.datasets[datasetName]
              ?: error("Dataset '$datasetName' not found in FederateContext")
            val readers = versions.map { datasets.openToRead(DatasetIdentity(datasetName, it)) }
            val composite = CompositeDatasetReader(readers)
            val capped = if (slice != null) CappedDatasetReader(composite, slice) else composite
            capped.use { DatasetMaterializer.materialize(it, schema, datasetOutputPath) }
          }
        }

        StateZip.unzipState(ctx.input).use { inputStateDir ->
          StateZip.tmpDir().use { outputStateDir ->
            bridge.train(
              modelPath = plan.modelPtPath.toString(),
              configPath = plan.configJsonPath.toString(),
              inputStatePath = "${inputStateDir.path}/tensors.safetensors",
              datasetDir = datasetsDir.toString(),
              outputStatePath = "${outputStateDir.path}/tensors.safetensors",
              device = device,
            )
            StateZip.zipState(outputStateDir.path, ctx.output)
          }
        }
      } finally {
        datasetsDir.toFile().deleteRecursively()
      }
    }
  }
}
