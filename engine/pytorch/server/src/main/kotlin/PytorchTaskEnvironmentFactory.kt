package org.jetbrains.ifed.engine.pytorch.server

import org.jetbrains.ifed.engine.api.common.ExecutionEngineType
import org.jetbrains.ifed.engine.api.server.NoopTaskEnvironment
import org.jetbrains.ifed.engine.api.server.TaskEnvironment
import org.jetbrains.ifed.engine.api.server.TaskEnvironmentFactory
import org.jetbrains.ifed.engine.pytorch.common.Pyproject
import java.nio.file.Path
import kotlin.io.path.exists

class PytorchTaskEnvironmentFactory(
  private val baseVenvDir: Path,
  private val pipPolicy: PipInstallPolicy,
) : TaskEnvironmentFactory {

  private val catalog: Map<String, String> by lazy { loadPytorchDependencies() }

  override fun create(engineType: ExecutionEngineType, envDir: Path): TaskEnvironment {
    if (engineType != ExecutionEngineType.PYTORCH) return NoopTaskEnvironment
    val pyproject = envDir.resolve("env/pyproject.toml")
    if (!pyproject.exists()) return NoopTaskEnvironment
    val deps = Pyproject.parse(pyproject.toFile().readText(), catalog)
    if (deps.extras.isEmpty()) return NoopTaskEnvironment
    return PytorchTaskEnvironment(envDir, baseVenvDir, catalog, pipPolicy)
  }

  override fun dependencies(engineType: ExecutionEngineType): Map<String, String> {
    if (engineType != ExecutionEngineType.PYTORCH) return emptyMap()
    return catalog
  }

  companion object {
    fun loadPytorchDependencies(): Map<String, String> {
      val content = PytorchTaskEnvironmentFactory::class.java
        .getResourceAsStream("/pyproject.toml")
        ?.bufferedReader()?.readText()
        ?: error("pyproject.toml not found in engine:pytorch:server resources")
      return Pyproject.parseDependencies(content)
    }
  }
}
