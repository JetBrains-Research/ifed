package org.jetbrains.ifed.agent.factory

import org.jetbrains.ifed.agent.core.AgentApi
import org.jetbrains.ifed.agent.core.AgentRuntime
import org.jetbrains.ifed.agent.core.AgentRuntimeContext
import org.jetbrains.ifed.agent.core.ChronicleQueueTaskHistory
import org.jetbrains.ifed.agent.core.CpuAwareSystemLoadDetector
import org.jetbrains.ifed.agent.core.TaskExecutor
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

data class AgentConfig(
  val serverEndpoint: String,
  val population: String,
  val version: Version,
  val cacheDir: Path,
  val retryDelay: Duration = Duration.ofSeconds(1),
  val storageOverride: ArtifactStorageSpec? = null
)

object AgentFactory {
  suspend fun create(config: AgentConfig): AgentApi {
    val assigner = AssignerClient(config.serverEndpoint)
    return createWithAssigner(config, assigner)
  }

  private suspend fun createWithAssigner(
    config: AgentConfig,
    assigner: AssignerApi
  ): AgentApi {
    val appDir = config.cacheDir.resolve("apps")
    val datasets = ChronicleQueueDatasetStorage(
      ChronicleQueueDatasetStorageContext(appDir, 100)
    )

    val executor = TaskExecutor(
      config.cacheDir.resolve("executor"),
      datasets,
      config.storageOverride
    )

    val history = ChronicleQueueTaskHistory(config.cacheDir.resolve("history"))
    val supervisor = CpuAwareSystemLoadDetector()
    val ctx = AgentRuntimeContext(
      population = config.population,
      version = config.version,
      retryDelay = config.retryDelay,
      storageOverride = config.storageOverride
    )

    return AgentRuntime(ctx, assigner, executor, history, datasets, supervisor)
  }
}
