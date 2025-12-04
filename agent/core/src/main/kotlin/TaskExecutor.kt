package org.jetbrains.ifed.agent.core

import org.jetbrains.ifed.artifactStorage.factory.createArtifactStorage
import org.jetbrains.ifed.assigner.api.http.AgentTask
import org.jetbrains.ifed.dataset.api.DatasetStorage
import org.jetbrains.ifed.engine.api.FederateContext
import java.nio.file.Path

class TaskExecutor(private val workDir: Path, private val datasets: DatasetStorage) {
  private val engines = AgentEngineFactory()
  suspend fun execute(task: AgentTask): Path {
    val engine = engines.create(task.engine.type)
    val storage = createArtifactStorage(task.storage)
    val outputPath = workDir.resolve("output.ckpt")

    engine.federate(
      FederateContext(
        plan = storage.read(task.plan),
        input = storage.download(task.sourceCheckpoint, workDir.resolve("input.ckpt")),
        output = outputPath,
        datasets = task.datasets.mapValues { (_, uri) ->
          datasets.openToRead(uri).iterate().map { it as Any }
        }
      )
    )

    return outputPath
  }
}
