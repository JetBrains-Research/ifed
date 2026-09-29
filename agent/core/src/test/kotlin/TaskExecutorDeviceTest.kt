package org.jetbrains.ifed.agent.core

import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.artifactStorage.factory.createArtifactStorage
import org.jetbrains.ifed.assigner.api.http.AgentTask
import org.jetbrains.ifed.common.types.AssignSeparationPolicy
import org.jetbrains.ifed.common.types.ComputationPolicy
import org.jetbrains.ifed.common.types.Requirements
import org.jetbrains.ifed.engine.api.agent.AgentEngine
import org.jetbrains.ifed.engine.api.agent.AgentEngineFactory
import org.jetbrains.ifed.engine.api.agent.FederateContext
import org.jetbrains.ifed.engine.api.common.ComputationEngine
import org.jetbrains.ifed.engine.api.common.ExecutionEngineType
import org.jetbrains.ifed.population.Population
import org.jetbrains.ifed.population.VersionRange
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals

class TaskExecutorDeviceTest {
  @Test
  fun `automatic tasks use CPU after GPU diagnostics withdraw the device`(@TempDir dir: Path) = runTest {
    val storage = ArtifactStorageSpec.Fs(Files.createDirectories(dir.resolve("storage")))
    val artifact = createArtifactStorage(storage).use { it.write("input", byteArrayOf(1).inputStream()) }
    val task = AgentTask(
      taskId = "task", iterationId = "iteration", iterationNumber = 1,
      population = Population("test", 1, VersionRange.of("1.0.0")),
      engine = ComputationEngine(ExecutionEngineType.PYTORCH),
      policy = ComputationPolicy(emptyList(), AssignSeparationPolicy(0), Requirements()),
      plan = artifact, state = artifact, storage = storage,
    )
    val devices = mutableListOf<String?>()
    val engines = object : AgentEngineFactory {
      override suspend fun start() {}
      override fun close() {}
      override fun create(type: ExecutionEngineType) = object : AgentEngine {
        override suspend fun federate(ctx: FederateContext) { devices.add(ctx.device) }
      }
    }
    var gpuDevice: String? = "mps"
    TaskExecutor(dir.resolve("work"), engines, gpuDevice = { gpuDevice }).use { executor ->
      executor.execute(task).use {}
      gpuDevice = null
      executor.execute(task).use {}
      gpuDevice = "mps"
      executor.execute(task.copy(policy = task.policy.copy(require = Requirements(gpu = false)))).use {}
    }
    assertEquals(listOf<String?>("mps", "cpu", "cpu"), devices)
  }
}
