package org.jetbrains.ifed.agent.factory

import org.jetbrains.ifed.agent.core.*
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.assigner.api.http.AssignerApi
import org.jetbrains.ifed.assigner.client.AssignerClient
import org.jetbrains.ifed.dataset.api.DatasetRecord
import org.jetbrains.ifed.dataset.api.DatasetStorage
import org.jetbrains.ifed.dataset.api.RetentionPolicy
import org.jetbrains.ifed.dataset.chronicleQueue.ChronicleQueueDatasetStorage
import org.jetbrains.ifed.dataset.chronicleQueue.ChronicleQueueDatasetStorageContext
import org.jetbrains.ifed.population.Version
import java.nio.file.Path
import java.time.Duration

data class AgentFactoryConfig(
  val serverEndpoint: String,
  val population: String,
  val version: String,
  val cacheDir: Path,
  val datasets: Map<String, Sequence<Map<String, Any>>> = emptyMap(),
  val retryDelay: Duration = Duration.ofSeconds(1),
  val storageOverride: ArtifactStorageSpec? = null
)

object AgentFactory {
  suspend fun create(config: AgentFactoryConfig): AgentPluginApi {
    val assigner = AssignerClient(config.serverEndpoint)
    return createWithAssigner(config, assigner)
  }

  suspend fun createWithAssigner(
    config: AgentFactoryConfig,
    assigner: AssignerApi
  ): AgentPluginApi {
    val appDir = config.cacheDir.resolve("apps")
    val datasets = ChronicleQueueDatasetStorage(
      ChronicleQueueDatasetStorageContext(appDir, 100)
    )

    config.datasets.forEach { (name, records) ->
      datasets.openToWrite(name, RetentionPolicy()).use { writer ->
        records.forEach { writer.write(DatasetRecord(it)) }
      }
    }

    val executor = TaskExecutor(
      config.cacheDir.resolve("executor"),
      datasets,
      config.storageOverride
    )

    val history = ChronicleQueueTaskHistory(config.cacheDir.resolve("history"))
    val supervisor = createSystemLoadDetector()
    val ctx = AgentRuntimeContext(
      population = config.population,
      version = Version.parse(config.version),
      retryDelay = config.retryDelay,
      storageOverride = config.storageOverride
    )

    val runtime = AgentRuntime(ctx, assigner, executor, history, datasets, supervisor)
    return AgentPluginApiImpl(runtime)
  }

  private fun createSystemLoadDetector(): SystemLoadDetector {
    val hasSchedulerConfig = System.getProperty("scheduler.idle.cpu.threshold.perc") != null ||
                              System.getProperty("scheduler.busy.cpu.threshold.perc") != null ||
                              System.getenv("SCHEDULER_IDLE_CPU_THRESHOLD_PERC") != null ||
                              System.getenv("SCHEDULER_BUSY_CPU_THRESHOLD_PERC") != null

    return if (hasSchedulerConfig) {
      CpuAwareSystemLoadDetector()
    } else {
      SystemLoadDetectorNoOp()
    }
  }
}

private class AgentPluginApiImpl(
  private val runtime: AgentRuntime
) : AgentPluginApi {
  override fun start() = runtime.start()

  override fun status() = runtime.status()

  override suspend fun stop() = runtime.stop()

  override fun close() = runtime.close()
}
