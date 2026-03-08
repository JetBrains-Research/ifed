package org.jetbrains.ifed.agent.factory

import org.jetbrains.ifed.agent.api.AgentApi
import org.jetbrains.ifed.agent.core.*
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.assigner.api.http.AssignerApi
import org.jetbrains.ifed.assigner.client.AssignerClient
import org.jetbrains.ifed.dataset.api.RetentionPolicy
import org.jetbrains.ifed.dataset.chronicleQueue.ChronicleQueueDatasetStorage
import org.jetbrains.ifed.dataset.chronicleQueue.ChronicleQueueDatasetStorageContext
import org.jetbrains.ifed.engine.factory.sandbox.agent.SandboxAgentEngineConfig
import org.jetbrains.ifed.engine.factory.sandbox.agent.SandboxAgentEngineFactory
import org.jetbrains.ifed.engine.sandbox.isolation.api.IsolationConfig
import org.jetbrains.ifed.engine.sandbox.pool.WorkerPoolConfig
import org.jetbrains.ifed.population.Version
import kotlin.time.Duration.Companion.days
import java.nio.file.Path
import java.time.Duration

data class AgentConfig(
  val serverEndpoint: String,
  val population: String,
  val version: Version,
  val cacheDir: Path,
  val retryDelay: Duration = Duration.ofSeconds(1),
  val storageOverride: ArtifactStorageSpec? = null,
  val memoryLimitMb: Int = 512,
  val cpuLimit: Int = 1,
  val workerCount: Int = 1,
  val workerIdleTimeout: Duration = Duration.ofMinutes(10),
  val datasetRetentionFrequency: Long = 100,
  val historyMaxSizeBytes: Long = 100L * 1024 * 1024,
  val historyMaxAgeDays: Long = 7,
  val server: AssignerApi? = null, // for simulation only, overrides serverEndpoint
  val supervisor: CpuAwareSystemLoadDetectorConfig? = null,
  val datasetRetention: RetentionPolicy = RetentionPolicy(),
  val datastoreDir: Path? = null, // overrides cacheDir.resolve("datastore") when set
)

object AgentFactory {
  fun create(config: AgentConfig): AgentApi {
    val assigner = config.server ?: AssignerClient(config.serverEndpoint)
    val datastoreDir = config.datastoreDir ?: config.cacheDir.resolve("datastore")
    val datasets = ChronicleQueueDatasetStorage(
      ChronicleQueueDatasetStorageContext(
        datastoreDir = datastoreDir,
        retentionFrequency = config.datasetRetentionFrequency,
      )
    )

    val pidCollector = WorkloadPidCollector()
    val engines = SandboxAgentEngineFactory(
      SandboxAgentEngineConfig(
        datasetDir = datastoreDir.toString(),
        pool = WorkerPoolConfig(
          workerCount = config.workerCount,
          idleTimeout = config.workerIdleTimeout,
        ),
        isolation = IsolationConfig(
          memoryLimitMb = config.memoryLimitMb,
          cpuLimit = config.cpuLimit,
          readablePaths = listOf(datastoreDir),
        ),
      ),
      pidObserver = pidCollector
    )

    val executor = TaskExecutor(config.cacheDir.resolve("executor"), engines, config.storageOverride)
    val historyRetention = RetentionPolicy(
      maxSizeBytes = config.historyMaxSizeBytes,
      maxAge = config.historyMaxAgeDays.days,
    )
    val history = TaskHistoryStorage(datasets, historyRetention)
    val supervisor = config.supervisor?.let { CpuAwareSystemLoadDetector(it, pidCollector) } ?: SystemLoadDetectorNoOp()
    val ctx = AgentRuntimeContext(
      population = config.population,
      version = config.version,
      retryDelay = config.retryDelay,
      storageOverride = config.storageOverride,
      datasetRetention = config.datasetRetention,
    )

    return AgentRuntime(ctx, assigner, executor, history, datasets, supervisor)
  }
}
