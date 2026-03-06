package org.jetbrains.ifed.agent.core

import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.artifactStorage.api.withOverride
import org.jetbrains.ifed.artifactStorage.factory.createArtifactStorage
import org.jetbrains.ifed.assigner.api.http.AgentTask
import org.jetbrains.ifed.engine.api.agent.AgentEngineFactory
import org.jetbrains.ifed.engine.api.agent.FederateContext
import java.nio.file.Path

class TaskExecutor(
  private val workDir: Path,
  private val engines: AgentEngineFactory,
  private val storageOverride: ArtifactStorageSpec? = null,
) : AutoCloseable {
  suspend fun start() {
    engines.start()
  }

  suspend fun execute(task: AgentTask, datasetVersions: Map<String, List<String>> = emptyMap()): Path {
    val outputPath = workDir.resolve("output.state")
    val inputStatePath = workDir.resolve("input.state")
    val planPath = workDir.resolve("plan")
    try {
      val engine = engines.create(task.engine.type)
      createArtifactStorage(task.storage.withOverride(storageOverride)).use { storage ->
        engine.federate(
          FederateContext(
            plan = storage.download(task.plan, planPath).toString(),
            input = storage.download(task.state, inputStatePath).toString(),
            output = outputPath.toString(),
            datasetVersions = datasetVersions,
          )
        )
      }
    } finally {
      inputStatePath.toFile().delete()
      planPath.toFile().delete()
    }

    return outputPath
  }

  override fun close() {
    engines.close()
  }
}
