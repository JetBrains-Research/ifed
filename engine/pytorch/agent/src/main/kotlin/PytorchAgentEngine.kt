package org.jetbrains.ifed.engine.pytorch.agent

import org.jetbrains.ifed.common.std.deleteRecursivelyNoFollow
import org.jetbrains.ifed.dataset.api.DatasetIdentity
import org.jetbrains.ifed.dataset.api.DatasetReader
import org.jetbrains.ifed.dataset.api.DatasetRecord
import org.jetbrains.ifed.dataset.api.DatasetStorageView
import org.jetbrains.ifed.dataset.common.CompositeDatasetReader
import org.jetbrains.ifed.engine.api.agent.AgentEngine
import org.jetbrains.ifed.engine.api.agent.FederateContext
import org.jetbrains.ifed.engine.pytorch.common.DatasetMaterializer
import org.jetbrains.ifed.engine.pytorch.common.PytorchAgentPlanBundle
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
  }

  override suspend fun federate(ctx: FederateContext) {
    val device = ctx.device ?: bridge.detectDevice()
    require(device in VALID_DEVICES) { "Invalid device: '$device'. Must be one of: $VALID_DEVICES" }
    log.info("PyTorch federate phase (device={}, requested={})", device, ctx.device)
    PytorchAgentPlanBundle.load(Path.of(ctx.plan)).use { plan ->
      val datasetSchemas = plan.config.datasetSchemas()
      // No datasets is valid: a generator source() synthesizes its own training data.

      val datasetsDir = plan.modelPtPath.parent.resolve("datasets")
      Files.createDirectories(datasetsDir)
      try {
        // Timed INFO brackets so a stalled federate is diagnosable from the forwarded worker logs.
        for ((datasetName, schema) in datasetSchemas) {
          val datasetOutputPath = datasetsDir.resolve("$datasetName.safetensors")
          val slice = ctx.datasetSlice[datasetName]
          val versions = ctx.datasets[datasetName]
            ?: error("Dataset '$datasetName' not found in FederateContext")
          val readers = versions.map { datasets.openToRead(DatasetIdentity(datasetName, it)) }
          log.info("Materializing dataset {} ({} versions, slice={})", datasetName, versions.size, slice)
          val startNanos = System.nanoTime()
          val records = sliceWrap(CompositeDatasetReader(readers), slice).use {
            DatasetMaterializer.materialize(it, schema, datasetOutputPath)
          }
          log.info("Materialized dataset {}: {} records in {} ms", datasetName, records, (System.nanoTime() - startNanos) / 1_000_000)
        }

        Path.of(ctx.output).parent?.let { Files.createDirectories(it) }
        log.info("Training started (device={})", device)
        val trainStartNanos = System.nanoTime()
        bridge.train(
          modelPath = plan.modelPtPath.toString(),
          configPath = plan.configJsonPath.toString(),
          inputStatePath = ctx.input,
          datasetDir = datasetsDir.toString(),
          outputStatePath = ctx.output,
          device = device,
        )
        log.info("Training completed in {} ms", (System.nanoTime() - trainStartNanos) / 1_000_000)
      } finally {
        deleteRecursivelyNoFollow(datasetsDir)
      }
    }
  }
}

private fun sliceWrap(underlying: DatasetReader, slice: Int?): DatasetReader {
  if (slice == null) return underlying
  return object : DatasetReader {
    override suspend fun count(): Long = min(underlying.count(), slice.toLong())
    override suspend fun iterate(): Sequence<DatasetRecord> = underlying.iterate().take(slice)
    override fun close() = underlying.close()
  }
}
