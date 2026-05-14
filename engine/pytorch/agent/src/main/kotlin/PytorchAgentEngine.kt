package org.jetbrains.ifed.engine.pytorch.agent

import com.fasterxml.jackson.databind.ObjectMapper
import org.jetbrains.ifed.dataset.api.DatasetIdentity
import org.jetbrains.ifed.dataset.api.DatasetReader
import org.jetbrains.ifed.dataset.api.DatasetRecord
import org.jetbrains.ifed.dataset.api.DatasetStorageView
import org.jetbrains.ifed.dataset.common.CompositeDatasetReader
import org.jetbrains.ifed.engine.api.agent.AgentEngine
import org.jetbrains.ifed.engine.api.agent.FederateContext
import org.jetbrains.ifed.engine.pytorch.common.ConverterDescriptor
import org.jetbrains.ifed.engine.pytorch.common.DatasetMaterializer
import org.jetbrains.ifed.engine.pytorch.common.PytorchAgentPlanBundle
import org.jetbrains.ifed.engine.pytorch.common.metadataFieldsToSchema
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import kotlin.math.min

class PytorchAgentEngine(
  private val datasets: DatasetStorageView,
  private val bridge: LibtorchBridge,
  /** Required when `preprocess_cache=true`; null disables cross-iteration caching. */
  private val cacheDir: Path? = null,
) : AgentEngine {
  companion object {
    private val log = LoggerFactory.getLogger(PytorchAgentEngine::class.java)
    private val VALID_DEVICES = setOf("cpu", "cuda", "mps")
  }

  override suspend fun federate(ctx: FederateContext) {
    val device = ctx.device ?: bridge.detectDevice()
    require(device in VALID_DEVICES) { "Invalid device: '$device'. Must be one of: $VALID_DEVICES" }
    log.info("PyTorch federate phase (device={}, requested={})", device, ctx.device)
    PytorchAgentPlanBundle.load(Path.of(ctx.plan)).use { plan ->
      val config = plan.config.toPlanConfig()
      require(ctx.datasets.isNotEmpty() || config.converters.isNotEmpty()) { "No datasets or converters provided" }

      val datasetsDir = plan.modelPtPath.parent.resolve("datasets")
      Files.createDirectories(datasetsDir)
      try {
        for ((datasetName, schema) in config.datasets) {
          if (config.converters.containsKey(datasetName)) continue
          val datasetOutputPath = datasetsDir.resolve("$datasetName.safetensors")
          val slice = ctx.datasetSlice[datasetName]
          val versions = ctx.datasets[datasetName]
            ?: error("Dataset '$datasetName' not found in FederateContext")
          val meta = datasets.metadata(DatasetIdentity(datasetName, versions.first()))
          val fullSchema = metadataFieldsToSchema(meta.fields).toMutableMap()
          fullSchema.putAll(schema)
          val readers = versions.map { datasets.openToRead(DatasetIdentity(datasetName, it)) }
          sliceWrap(CompositeDatasetReader(readers), slice).use {
            DatasetMaterializer.materialize(it, fullSchema, datasetOutputPath)
          }
        }

        if (config.converters.isNotEmpty()) {
          val converterOrder = topoSortConverters(config.converters)
          for (targetName in converterOrder) {
            val conv = config.converters[targetName] ?: continue
            val converterPt = plan.converterPts[targetName]
              ?: error("Converter .pt not found for dataset '$targetName'")
            val outputPath = datasetsDir.resolve("$targetName.safetensors")
            val sourcesJson = if (conv.sourceDatasets.isNotEmpty()) {
              val map = conv.sourceDatasets.associate {
                it.param to datasetsDir.resolve("${it.dataset}.safetensors").toString()
              }
              ObjectMapper().writeValueAsString(map)
            } else "{}"
            bridge.runBatchConverter(
              converterPtPath = converterPt.toString(),
              sourceDatasetsJson = sourcesJson,
              outputPath = outputPath.toString(),
              device = device,
            )
          }
        }

        // Fail loudly on missing cacheDir; silent fallback would mask
        // cache-poisoning attempts.
        val cacheDirArg = if (plan.config.preprocessCache) {
          checkNotNull(cacheDir) {
            "preprocess_cache=true requires cacheDir to be configured on PytorchAgentEngine"
          }
          Files.createDirectories(cacheDir)
          cacheDir.toString()
        } else {
          ""
        }

        Path.of(ctx.output).parent?.let { Files.createDirectories(it) }
        bridge.train(
          modelPath = plan.modelPtPath.toString(),
          configPath = plan.configJsonPath.toString(),
          inputStatePath = ctx.input,
          datasetDir = datasetsDir.toString(),
          outputStatePath = ctx.output,
          device = device,
          cacheDir = cacheDirArg,
        )
      } finally {
        datasetsDir.toFile().deleteRecursively()
      }
    }
  }
}

/** Yields the first [slice] records (with clamped count) when set; identity otherwise. */
private fun sliceWrap(underlying: DatasetReader, slice: Int?): DatasetReader {
  if (slice == null) return underlying
  return object : DatasetReader {
    override suspend fun count(): Long = min(underlying.count(), slice.toLong())
    override suspend fun iterate(): Sequence<DatasetRecord> = underlying.iterate().take(slice)
    override fun close() = underlying.close()
  }
}

private fun topoSortConverters(converters: Map<String, ConverterDescriptor>): List<String> {
  val ordered = mutableListOf<String>()
  val visited = mutableSetOf<String>()
  fun visit(name: String) {
    if (name in visited) return
    val conv = converters[name] ?: return
    for (src in conv.sourceDatasets.map { it.dataset }) {
      if (src in converters) visit(src)
    }
    visited.add(name)
    ordered.add(name)
  }
  for (name in converters.keys) visit(name)
  return ordered
}
