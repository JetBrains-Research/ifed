package org.jetbrains.ifed.agent.core

import org.jetbrains.ifed.artifactStorage.factory.createArtifactStorage
import org.jetbrains.ifed.assigner.api.http.AgentTask
import org.jetbrains.ifed.dataset.api.DatasetStorage
import org.jetbrains.ifed.engine.api.FederateContext
import java.nio.file.Path

class TaskExecutor(private val workDir: Path, private val datasets: DatasetStorage) {
  private val engines = AgentEngineFactory()
  suspend fun execute(task: AgentTask): Path {
    val outputPath = workDir.resolve("output.ckpt")
    val datasetMap = task.datasets.mapValues { (_, ref) -> datasets.openToRead(ref) }
    val inputStatePath = workDir.resolve("input.ckpt")
    try {
      val engine = engines.create(task.engine.type)
      val storage = createArtifactStorage(task.storage)
      engine.federate(
        FederateContext(
          plan = storage.read(task.plan),
          input = storage.download(task.sourceCheckpoint, inputStatePath),
          output = outputPath,
          getDataset = { name ->
            datasetMap[name]?.iterate() ?: throw IllegalArgumentException("Dataset '$name' not found")
          }
        )
      )
    } finally {
      datasetMap.values.forEach { it.close() }
      inputStatePath.toFile().delete()
    }

    return outputPath
  }
}
