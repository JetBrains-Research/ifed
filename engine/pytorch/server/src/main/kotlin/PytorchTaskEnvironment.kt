package org.jetbrains.ifed.engine.pytorch.server

import org.jetbrains.ifed.common.pyruntime.PythonRuntime
import org.jetbrains.ifed.common.pyruntime.PythonRuntimeProbe
import org.jetbrains.ifed.engine.api.server.LaunchConfig
import org.jetbrains.ifed.engine.api.server.TaskEnvironment
import java.nio.file.Path

/**
 * Every pytorch task runs in the one venv this executor was built with. A plan brings its
 * own code and its pure-python dependencies inside the bundle, so there is nothing
 * task-specific left to install.
 */
class PytorchTaskEnvironment(private val baseVenvDir: Path) : TaskEnvironment {
  companion object {
    /** Interpreter minor of the venv the workers run. */
    fun pythonVersion(baseVenvDir: Path): String = PythonRuntimeProbe.probe(baseVenvDir).version
  }

  // One environment for every task, so workers are interchangeable.
  override val descriptor: String = "pytorch"

  override fun install(targetDir: Path): LaunchConfig {
    val runtime = PythonRuntimeProbe.probe(baseVenvDir)
    return LaunchConfig(
      args = mapOf("--venv-dir" to baseVenvDir.toString()),
      // The worker cannot probe (posix_spawn is sandbox-blocked), so pass the
      // already-probed libpython + home explicitly.
      env = mapOf(
        "IFED_LIBPYTHON_PATH" to runtime.libpython.toAbsolutePath().toString(),
        "PYTHONHOME" to runtime.basePrefix.toAbsolutePath().toString(),
      ),
    )
  }

  override fun close() = Unit
}
