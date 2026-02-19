package org.jetbrains.ifed.agent.core

import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.artifactStorage.api.withOverride
import org.jetbrains.ifed.artifactStorage.factory.createArtifactStorage
import org.jetbrains.ifed.assigner.api.http.AgentTask
import org.jetbrains.ifed.dataset.api.DatasetStorage
import org.jetbrains.ifed.engine.api.agent.AgentEngineFactory
import org.jetbrains.ifed.engine.api.agent.FederateContext
import org.jetbrains.ifed.engine.factory.inproc.agent.InprocAgentEngineFactory
import java.nio.file.Path

class TaskExecutor(
  private val workDir: Path,
  private val datasets: DatasetStorage, // todo: do not pass here, init factory on client side
  private val engines: AgentEngineFactory = InprocAgentEngineFactory(), // todo: rm default
  private val storageOverride: ArtifactStorageSpec? = null,
) {
  suspend fun execute(task: AgentTask): Path {
    val outputPath = workDir.resolve("output.state")
    val inputStatePath = workDir.resolve("input.state")
    val planPath = workDir.resolve("plan")
    try {
      val engine = engines.create(task.engine.type) { datasets.openToRead(it).iterate() }
      createArtifactStorage(task.storage.withOverride(storageOverride)).use { storage ->

        engine.federate(
          FederateContext(
            plan = storage.download(task.plan, planPath).toString(),
            input = storage.download(task.state, inputStatePath).toString(),
            output = outputPath.toString(),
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
