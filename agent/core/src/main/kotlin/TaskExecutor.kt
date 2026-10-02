package org.jetbrains.ifed.agent.core

import kotlinx.coroutines.withContext
import org.jetbrains.ifed.engine.api.common.WarningCollector
import org.jetbrains.ifed.engine.api.common.ExecutionWarnings
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorage
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.artifactStorage.api.withOverride
import org.jetbrains.ifed.artifactStorage.factory.createArtifactStorage
import org.jetbrains.ifed.assigner.api.http.AgentTask
import org.jetbrains.ifed.engine.api.agent.AgentEngineFactory
import org.jetbrains.ifed.engine.api.agent.FederateContext
import org.jetbrains.ifed.engine.api.common.ExecutionFailure
import org.jetbrains.ifed.engine.api.common.FailureReason
import org.jetbrains.ifed.engine.api.common.ExecutionStage
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

class TaskExecutor(
  private val workDir: Path,
  private val engines: AgentEngineFactory,
  private val storageOverride: ArtifactStorageSpec? = null,
  // A supplier, not a value: the device is only known once sandbox diagnostics have run, which an
  // assigner outage can postpone past the executor's construction.
  private val gpuDevice: () -> String? = { null },
) : AutoCloseable {
  private val storageCache = ConcurrentHashMap<ArtifactStorageSpec, ArtifactStorage>()
  private val planCache = PlanArtifactCache(workDir)

  private fun getStorage(spec: ArtifactStorageSpec): ArtifactStorage =
    storageCache.computeIfAbsent(spec.withOverride(storageOverride)) { createArtifactStorage(it) }

  suspend fun start() {
    engines.start()
  }

  suspend fun execute(
    task: AgentTask,
    datasetVersions: Map<String, List<String>> = emptyMap(),
    datasetSlice: Map<String, Int> = emptyMap(),
  ): TaskResult {
    val result = TaskResult.create(workDir)
    val taskDir = result.directory
    val outputPath = result.path
    val inputStatePath = taskDir.resolve("input.state")
    val planPath = taskDir.resolve("plan")
    try {
      val engine = engines.create(task.engine.type)
      val storage = getStorage(task.storage)
      val (plan, input) = coroutineScope {
        val planDeferred = async {
          artifactTransfer(ExecutionStage.PLAN_DOWNLOAD) { planCache.download(storage, task.plan, planPath) }
        }
        val inputDeferred = async {
          artifactTransfer(ExecutionStage.INPUT_STATE_DOWNLOAD) { storage.download(task.state, inputStatePath) }
        }
        planDeferred.await() to inputDeferred.await()
      }
      val required = task.policy.require
      val detected = gpuDevice()
      require(required.gpuDevice == null || required.gpuDevice in setOf("cuda", "mps")) { "Invalid GPU backend requirement" }
      require(required.gpuDevice == null || required.gpu != false) { "GPU backend conflicts with CPU execution" }
      val gpuRequired = required.gpu == true || required.gpuDevice != null
      if ((gpuRequired && detected !in setOf("cuda", "mps")) ||
          (required.gpuDevice != null && detected != required.gpuDevice)) {
        throw ExecutionFailure(FailureReason.GPU_UNAVAILABLE, ExecutionStage.PLAN_LOADING)
      }
      val device = if (required.gpu == false) "cpu" else detected ?: "cpu"
      val warnings = WarningCollector()
      withContext(ExecutionWarnings.context(warnings)) {
        runCatching {
          engine.federate(FederateContext(
            plan = plan.toString(), input = input.toString(), output = outputPath.toString(),
            datasets = datasetVersions, device = device,
            allowCpuFallback = !gpuRequired && required.gpu != false,
            datasetSlice = datasetSlice, taskId = task.taskId,
          ))
        }
      }.getOrThrow()
      result.warnings = warnings.snapshot()
      Files.deleteIfExists(inputStatePath)
      Files.deleteIfExists(planPath)
      return result
    } catch (error: Throwable) {
      result.use { throw error }
    }
  }

  override fun close() {
    closeResources(storageCache.entries.map { (spec, storage) ->
      AutoCloseable { storage.close(); storageCache.remove(spec, storage) }
    } + listOf(planCache, engines))
  }
}
