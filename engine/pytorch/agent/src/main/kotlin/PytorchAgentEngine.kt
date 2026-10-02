package org.jetbrains.ifed.engine.pytorch.agent

import org.jetbrains.ifed.common.std.deleteRecursivelyNoFollow
import org.jetbrains.ifed.common.std.ResourceScope
import org.jetbrains.ifed.engine.api.common.ExecutionProgress
import org.jetbrains.ifed.engine.api.common.ExecutionStage
import org.jetbrains.ifed.dataset.api.DatasetIdentity
import org.jetbrains.ifed.dataset.api.DatasetReader
import org.jetbrains.ifed.dataset.api.DatasetRecord
import org.jetbrains.ifed.dataset.api.DatasetStorageView
import org.jetbrains.ifed.dataset.common.CompositeDatasetReader
import org.jetbrains.ifed.engine.api.agent.AgentEngine
import org.jetbrains.ifed.engine.api.agent.FederateContext
import org.jetbrains.ifed.engine.pytorch.common.MaterializationLimitException
import org.jetbrains.ifed.engine.pytorch.common.DatasetMaterializer
import org.jetbrains.ifed.engine.pytorch.common.PytorchAgentPlanBundle
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicReference
import kotlin.io.path.listDirectoryEntries
import kotlin.math.min

class PytorchAgentEngine(
  private val datasets: DatasetStorageView,
  private val bridge: LibtorchBridge,
  private val materializationLimitBytes: Long = DatasetMaterializer.defaultLimitBytes(),
) : AgentEngine {
  companion object {
    private val log = LoggerFactory.getLogger(PytorchAgentEngine::class.java)
    private val VALID_DEVICES = setOf("cpu", "cuda", "mps")
    private const val HEARTBEAT_MS = 15_000L
  }

  override suspend fun federate(ctx: FederateContext): Unit = coroutineScope {
    val device = ctx.device ?: bridge.detectDevice()
    require(device in VALID_DEVICES) { "Invalid device: '$device'. Must be one of: $VALID_DEVICES" }
    log.info("PyTorch federate phase (device={}, requested={})", device, ctx.device)
    // Liveness + resource snapshot while the (otherwise silent) phases run: a stall reports its
    // phase + elapsed, and thread/fd/mmap counts climbing across iterations expose a worker leak.
    val phase = AtomicReference("starting")
    val startedNanos = System.nanoTime()
    val heartbeat = launch {
      while (isActive) {
        delay(HEARTBEAT_MS)
        log.info("federate heartbeat: phase={} elapsed={}s {}", phase.get(), (System.nanoTime() - startedNanos) / 1_000_000_000, procStats())
      }
    }
    try {
      ExecutionProgress.report(ExecutionStage.PLAN_LOADING)
      PytorchAgentPlanBundle.load(Path.of(ctx.plan)).use { plan ->
        val datasetSchemas = plan.config.datasetSchemas()
        // No datasets is valid: a generator source() synthesizes its own training data.

        val datasetsDir = plan.modelPtPath.parent.resolve("datasets")
        Files.createDirectories(datasetsDir)
        AutoCloseable { deleteRecursivelyNoFollow(datasetsDir) }.use {
          // Timed INFO brackets so a stalled federate is diagnosable from the forwarded worker logs.
          ExecutionProgress.report(ExecutionStage.DATASET_MATERIALIZATION)
          var materializedBytes = 0L
          for ((datasetName, schema) in datasetSchemas) {
            val datasetOutputPath = datasetsDir.resolve("$datasetName.safetensors")
            val slice = ctx.datasetSlice[datasetName]
            val versions = ctx.datasets[datasetName]
              ?: error("Dataset '$datasetName' not found in FederateContext")
            phase.set("materialize:$datasetName")
            log.info("Materializing dataset {} ({} versions, slice={})", datasetName, versions.size, slice)
            val startNanos = System.nanoTime()
            val records = ResourceScope().use { resources ->
              val readers = versions.map { version ->
                resources.open { datasets.openToRead(DatasetIdentity(datasetName, version)) }
              }
              DatasetMaterializer.materialize(
                sliceWrap(CompositeDatasetReader(readers), slice),
                schema, datasetOutputPath, materializationLimitBytes, datasetName
              )
            }
            val bytes = Files.size(datasetOutputPath)
            if (bytes > materializationLimitBytes - materializedBytes) throw MaterializationLimitException()
            materializedBytes += bytes
            log.info("Materialized dataset {}: {} records in {} ms", datasetName, records, (System.nanoTime() - startNanos) / 1_000_000)
          }

          Path.of(ctx.output).parent?.let { Files.createDirectories(it) }
          phase.set("train")
          log.info("Training started (device={})", device)
          val trainStartNanos = System.nanoTime()
          bridge.train(
            modelPath = plan.modelPtPath.toString(),
            configPath = plan.configJsonPath.toString(),
            inputStatePath = ctx.input,
            datasetDir = datasetsDir.toString(),
            outputStatePath = ctx.output,
            device = device,
            allowCpuFallback = ctx.allowCpuFallback,
          )
          log.info("Training completed in {} ms", (System.nanoTime() - trainStartNanos) / 1_000_000)
        }
      }
    } finally {
      heartbeat.cancel()
    }
  }

  // Worker self-stats — the sandbox blocks external inspection, so the worker reports its own
  // thread/fd/mmap counts; climbing across iterations is the signature of a per-worker leak.
  private fun procStats(): String = try {
    val threads = Path.of("/proc/self/task").listDirectoryEntries().size
    val fds = Path.of("/proc/self/fd").listDirectoryEntries().size
    val maps = Files.newBufferedReader(Path.of("/proc/self/maps")).useLines { it.count() }
    "threads=$threads fds=$fds maps=$maps"
  } catch (e: Exception) {
    "procStats=unavailable"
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
