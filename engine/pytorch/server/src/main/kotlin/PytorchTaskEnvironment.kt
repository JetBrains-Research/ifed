package org.jetbrains.ifed.engine.pytorch.server

import org.jetbrains.ifed.engine.api.server.LaunchConfig
import org.jetbrains.ifed.engine.api.server.TaskEnvironment
import org.jetbrains.ifed.engine.pytorch.common.Pyproject
import java.nio.file.Path
import kotlin.io.path.readText

class PytorchTaskEnvironment(
  private val envDir: Path,
  private val baseVenvDir: Path,
  private val catalog: Map<String, String>,
  private val pipPolicy: PipInstallPolicy,
) : TaskEnvironment {

  override val descriptor: String = Pyproject.taskEnvironmentKey(
    envDir.resolve("env/pyproject.toml").readText()
  )

  override fun install(targetDir: Path): LaunchConfig {
    val builder = PerTaskVenvBuilder(baseVenvDir, targetDir.parent, pipPolicy, catalog)
    val pyprojectFile = envDir.resolve("env/pyproject.toml")
    val venvPath = builder.build(targetDir.fileName.toString(), pyprojectFile)
    val runtime = PytorchServerRuntimeProbe.probe(venvPath)
    return LaunchConfig(
      extraArgs = listOf("--venv-dir", venvPath.toString()),
      extraEnv = mapOf("IFED_LIBPYTHON_PATH" to runtime.libpython.toAbsolutePath().toString()),
    )
  }

  override fun close() {}
}
