package org.jetbrains.ifed.agent.core

import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.artifactStorage.api.withOverride
import org.jetbrains.ifed.artifactStorage.factory.createArtifactStorage
import org.jetbrains.ifed.assigner.api.http.AgentTask
import org.jetbrains.ifed.dataset.api.DatasetStorage
import org.jetbrains.ifed.engine.agentSide.api.FederateContext
import java.nio.file.Path

class TaskExecutor(
  private val workDir: Path,
  private val datasets: DatasetStorage,
  private val storageOverride: ArtifactStorageSpec? = null
) {
  private val engines = AgentEngineFactory()
  suspend fun execute(task: AgentTask): Path {
    val outputPath = workDir.resolve("output.state")
    val inputStatePath = workDir.resolve("input.state")
    try {
      val engine = engines.create(task.engine.type)
      createArtifactStorage(task.storage.withOverride(storageOverride)).use { storage ->
        storage.read(task.plan).use { plan ->
          engine.federate(
            FederateContext(
              plan = plan,
              input = storage.download(task.state, inputStatePath),
              output = outputPath,
              getDataset = { datasets.openToRead(it).iterate() }
            )
          )
        }
      }
    } finally {
      inputStatePath.toFile().delete()
    }

    return outputPath
  }
}
