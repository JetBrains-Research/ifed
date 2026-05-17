package org.jetbrains.ifed.engine.pytorch.server

import org.jetbrains.ifed.engine.api.server.LaunchConfig
import org.jetbrains.ifed.engine.api.server.NoopTaskEnvironment
import org.jetbrains.ifed.engine.api.server.TaskEnvironment
import org.jetbrains.ifed.engine.pytorch.common.Pyproject
import org.jetbrains.ifed.engine.pytorch.common.TaskDependencies
import org.slf4j.LoggerFactory
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.readText

class PytorchTaskEnvironment private constructor(
  private val pyprojectFile: Path,
  private val deps: TaskDependencies,
  private val baseVenvDir: Path,
  private val catalog: Map<String, String>,
  private val pipPolicy: PipInstallPolicy,
) : TaskEnvironment {
  companion object {
    private val log = LoggerFactory.getLogger(PytorchTaskEnvironment::class.java)

    fun create(envDir: Path, baseVenvDir: Path, pipPolicy: PipInstallPolicy): TaskEnvironment {
      val pyproject = envDir.resolve("env/pyproject.toml")
      if (!pyproject.exists()) return NoopTaskEnvironment
      val catalog = loadPytorchDependencies()
      val deps = Pyproject.parse(pyproject.readText(), catalog)
      if (deps.extras.isEmpty()) return NoopTaskEnvironment
      return PytorchTaskEnvironment(pyproject, deps, baseVenvDir, catalog, pipPolicy)
    }

    fun loadPytorchDependencies(): Map<String, String> {
      val content = PytorchTaskEnvironment::class.java
        .getResourceAsStream("/pyproject.toml")
        ?.bufferedReader()?.readText()
        ?: error("pyproject.toml not found in engine:pytorch:server resources")
      return Pyproject.parseDependencies(content)
    }
  }

  override val descriptor: String = Pyproject.taskEnvironmentKey(pyprojectFile.readText())

  private var installedDir: Path? = null

  override fun install(targetDir: Path): LaunchConfig {
    val builder = PerTaskVenvBuilder(baseVenvDir, targetDir.parent, pipPolicy, catalog)
    val venvPath = builder.build(targetDir.fileName.toString(), pyprojectFile)
    installedDir = venvPath
    val runtime = PytorchServerRuntimeProbe.probe(venvPath)
    return LaunchConfig(
      args = mapOf("--venv-dir" to venvPath.toString()),
      env = mapOf("IFED_LIBPYTHON_PATH" to runtime.libpython.toAbsolutePath().toString()),
    )
  }

  override fun close() {
    installedDir?.let {
      log.debug("Cleaning up per-task venv: {}", it)
      it.toFile().deleteRecursively()
      installedDir = null
    }
  }
}
