package org.jetbrains.ifed.engine.factory.sandbox.server

import org.jetbrains.ifed.engine.api.common.ExecutionEngineType
import org.jetbrains.ifed.engine.api.server.NoopTaskEnvironment
import org.jetbrains.ifed.engine.api.server.TaskEnvironment
import org.jetbrains.ifed.engine.api.server.TaskEnvironmentFactory
import org.jetbrains.ifed.engine.pytorch.server.PipInstallPolicy
import org.jetbrains.ifed.engine.pytorch.server.PytorchTaskEnvironment
import java.nio.file.Path

class TaskEnvironmentFactoryImpl(
  private val baseVenvDir: Path,
  private val pipPolicy: PipInstallPolicy,
) : TaskEnvironmentFactory {

  override fun create(engineType: ExecutionEngineType, envDir: Path): TaskEnvironment = when (engineType) {
    ExecutionEngineType.PYTORCH -> PytorchTaskEnvironment(envDir, baseVenvDir, pipPolicy)
    else -> NoopTaskEnvironment
  }

  // ytodo: bad, need to create heavy object for just get dependencies
  override fun dependencies(): Map<String, Map<String, String>> = mapOf(
    "pytorch" to PytorchTaskEnvironment.catalog,
  )
}
