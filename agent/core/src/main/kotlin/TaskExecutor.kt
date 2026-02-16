package org.jetbrains.ifed.agent.core

import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.artifactStorage.api.withOverride
import org.jetbrains.ifed.artifactStorage.factory.createArtifactStorage
import org.jetbrains.ifed.assigner.api.http.AgentTask
import org.jetbrains.ifed.dataset.api.DatasetStorage
import org.jetbrains.ifed.engine.api.agent.FederateContext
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
    val planPath = workDir.resolve("plan")
    try {
      val engine = engines.create(task.engine.type)
      createArtifactStorage(task.storage.withOverride(storageOverride)).use { storage ->

        engine.federate(
          FederateContext(
            plan = storage.download(task.plan, planPath),
            input = storage.download(task.state, inputStatePath),
            output = outputPath,
            getDataset = { datasets.openToRead(it).iterate() }
          )
        )
      }
    } finally {
      inputStatePath.toFile().delete()
      planPath.toFile().delete()
    }

    return outputPath
  }
}
