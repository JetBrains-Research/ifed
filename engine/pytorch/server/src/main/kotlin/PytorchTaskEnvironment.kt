package org.jetbrains.ifed.engine.pytorch.server

import org.jetbrains.ifed.common.pyruntime.PythonRuntime
import org.jetbrains.ifed.common.pyruntime.PythonRuntimeProbe
import org.jetbrains.ifed.common.std.deleteRecursivelyNoFollow
import org.jetbrains.ifed.engine.api.server.LaunchConfig
import org.jetbrains.ifed.engine.api.server.TaskEnvironment
import org.jetbrains.ifed.engine.pytorch.common.Pyproject
import org.slf4j.LoggerFactory
import java.nio.file.Path
import kotlin.io.path.readText

class PytorchTaskEnvironment(
  envDir: Path,
  private val baseVenvDir: Path,
  private val pipPolicy: PipInstallPolicy,
) : TaskEnvironment {
  companion object {
    private val log = LoggerFactory.getLogger(PytorchTaskEnvironment::class.java)

    val catalog: Map<String, String> by lazy {
      val content = PytorchTaskEnvironment::class.java
        .getResourceAsStream("/pyproject.toml")
        ?.bufferedReader()?.readText()
        ?: error("pyproject.toml not found in engine:pytorch:server resources")
      Pyproject.parseDependencies(content)
    }

    val ifedVersion: String by lazy {
      catalog["ifed_sdk"] ?: error("ifed_sdk not found in catalog")
    }
  }

  private val pyprojectFile = envDir.resolve("pyproject.toml")
  private val deps = Pyproject.parse(pyprojectFile.readText(), catalog)
  private val hasExtras = deps.extras.isNotEmpty()

  override val descriptor: String = Pyproject.taskEnvironmentKey(pyprojectFile.readText())

  private var installedDir: Path? = null

  override fun install(targetDir: Path): LaunchConfig {
    if (!hasExtras) {
      val runtime = PythonRuntimeProbe.probe(baseVenvDir)
      return LaunchConfig(
        args = mapOf("--venv-dir" to baseVenvDir.toString()),
        env = workerEnv(runtime),
      )
    }
    val builder = PerTaskVenvBuilder(baseVenvDir, targetDir.parent, pipPolicy, catalog)
    val venvPath = builder.build(targetDir.fileName.toString(), pyprojectFile)
    installedDir = venvPath
    val runtime = PythonRuntimeProbe.probe(venvPath)
    return LaunchConfig(
      args = mapOf("--venv-dir" to venvPath.toString()),
      env = workerEnv(runtime),
    )
  }

  // The worker cannot probe (posix_spawn is sandbox-blocked), so pass the
  // already-probed libpython + home explicitly.
  private fun workerEnv(runtime: PythonRuntime): Map<String, String> = mapOf(
    "IFED_LIBPYTHON_PATH" to runtime.libpython.toAbsolutePath().toString(),
    "PYTHONHOME" to runtime.basePrefix.toAbsolutePath().toString(),
  )

  override fun close() {
    installedDir?.let {
      log.debug("Cleaning up per-task venv: {}", it)
      deleteRecursivelyNoFollow(it)
      installedDir = null
    }
  }
}
