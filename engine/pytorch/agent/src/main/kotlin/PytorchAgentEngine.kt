package org.jetbrains.ifed.engine.pytorch.agent

import org.jetbrains.ifed.dataset.api.DatasetIdentity
import org.jetbrains.ifed.dataset.api.DatasetReader
import org.jetbrains.ifed.dataset.api.DatasetRecord
import org.jetbrains.ifed.dataset.api.DatasetStorageView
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
  /**
   * Optional stable, agent-local directory used to persist the preprocess()
   * context across iterations when `config.preprocess_cache == true` (DPO/DRPO
   * with a frozen reference model). When null, cross-iteration caching is
   * disabled — preprocess is recomputed every federate() call.
   */
  private val cacheDir: Path? = null,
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
          val builderDesc = config.builders[datasetName]
          if (builderDesc != null) {
            val builderPt = plan.builderPts[datasetName] ?: error("Builder .pt not found for dataset '$datasetName'")
            val baseDataset = builderDesc.baseDataset
            if (baseDataset != null) {
              // Transformer: materialize base, run builder record-by-record.
              // Slice is applied to the base (physical) source — the builder consumes the last N base records.
              val baseVersions = ctx.datasets[baseDataset] ?: error("Dataset '$baseDataset' not found in FederateContext")
              val baseReaders = baseVersions.map { datasets.openToRead(DatasetIdentity(baseDataset, it)) }
              val baseSchema = builderDesc.baseSchema.ifEmpty { schema }
              val basePath = plan.modelPtPath.parent.resolve("base_$datasetName.safetensors")
              val baseSlice = ctx.datasetSlice[baseDataset]
              try {
                sliceWrap(CompositeDatasetReader(baseReaders), baseSlice).use { base ->
                  DatasetMaterializer.materialize(base, baseSchema, basePath)
                  bridge.runBuilderRecordByRecord(
                    builderPtPath = builderPt.toString(),
                    baseDatasetPath = basePath.toString(),
                    outputPath = datasetOutputPath.toString(),
                    generatorLimit = 0,
                    device = device,
                  )
                }
              } finally {
                basePath.toFile().delete()
              }
            } else {
              // Generator: run builder until None or generator limit.
              bridge.runBuilderRecordByRecord(
                builderPtPath = builderPt.toString(),
                baseDatasetPath = "",
                outputPath = datasetOutputPath.toString(),
                generatorLimit = GENERATOR_LIMIT,
                device = device,
              )
            }
          } else {
            // Physical dataset: materialize to file (apply slice if set).
            val slice = ctx.datasetSlice[datasetName]
            val versions = ctx.datasets[datasetName]
              ?: error("Dataset '$datasetName' not found in FederateContext")
            val readers = versions.map { datasets.openToRead(DatasetIdentity(datasetName, it)) }
            sliceWrap(CompositeDatasetReader(readers), slice).use {
              DatasetMaterializer.materialize(it, schema, datasetOutputPath)
            }
          }
        }

        // preprocess_cache is an opt-in agent promise that the preprocess output
        // is stable across iterations. If the plan requests caching but no
        // cacheDir is wired in, we previously logged a warn and silently
        // recomputed every iteration — masking the misconfiguration until
        // HIGH-1/HIGH-2 became exploitable. Fail loudly instead (Fix 7 / MED-5).
        val cacheDirArg = if (plan.config.preprocessCache) {
          checkNotNull(cacheDir) {
            "preprocess_cache=true requires cacheDir to be configured on PytorchAgentEngine"
          }
          Files.createDirectories(cacheDir)
          cacheDir.toString()
        } else {
          ""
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
              cacheDir = cacheDirArg,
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

/**
 * If [slice] is non-null, wraps [underlying] so it yields the first [slice] records
 * and reports a clamped [DatasetReader.count]. Otherwise returns [underlying]
 * unchanged. The wrapper delegates [DatasetReader.close] to [underlying].
 */
private fun sliceWrap(underlying: DatasetReader, slice: Int?): DatasetReader {
  if (slice == null) return underlying
  return object : DatasetReader {
    override suspend fun count(): Long = min(underlying.count(), slice.toLong())
    override suspend fun iterate(): Sequence<DatasetRecord> = underlying.iterate().take(slice)
    override fun close() = underlying.close()
  }
}
