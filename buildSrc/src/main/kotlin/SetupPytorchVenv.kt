package buildsrc.convention

import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction

/**
 * Gradle task that creates a Python venv and installs PyTorch dependencies.
 * Registered once in the root build via the convention plugin and shared
 * across all test tasks that need it via `dependsOn` + system property.
 */
abstract class SetupPytorchVenv : DefaultTask() {
  companion object {
    val REQUIRED_PACKAGES = listOf("torch>=2.0", "safetensors>=0.4", "pyyaml>=6.0", "packaging", "numpy")
    val COMPILER_DEPS = listOf("jinja2>=3.0", "autoflake>=2.0", "libcst>=1.0")
    // Pure-Python IFED packages reinstalled from source on every run so the venv never
    // serves stale compiler/sdk/server code. `native` ships a prebuilt bridge and is
    // installed only on first creation.
    val REFRESH_PACKAGES = listOf("sdk", "compiler", "server")
    val BOOTSTRAP_PACKAGES = listOf("sdk", "native", "compiler", "server")
  }

  @get:OutputDirectory
  abstract val venvDir: DirectoryProperty

  /** IFED Python sources whose changes must invalidate the venv. */
  @get:InputFiles
  @get:PathSensitive(PathSensitivity.RELATIVE)
  abstract val ifedSources: ConfigurableFileCollection

  /** Root of the IFED Python packages (`engine/pytorch/python`); configured at registration. */
  @get:Internal
  abstract val pythonPackageRoot: DirectoryProperty

  @TaskAction
  fun setup() {
    val dir = venvDir.get().asFile
    val pip = dir.resolve("bin/pip").absolutePath
    val pythonPkgDir = pythonPackageRoot.get().asFile

    if (!dir.resolve("bin/python").exists()) {
      val python = findSystemPython()
      logger.lifecycle("Creating PyTorch test venv at $dir")
      exec(python, "-m", "venv", dir.absolutePath)
      logger.lifecycle("Installing packages: $REQUIRED_PACKAGES")
      exec(pip, "install", "-q", *REQUIRED_PACKAGES.toTypedArray())
      exec(pip, "install", "-q", *COMPILER_DEPS.toTypedArray())
      for (pkg in BOOTSTRAP_PACKAGES) {
        exec(pip, "install", "-q", "--no-deps", pythonPkgDir.resolve(pkg).absolutePath)
      }
    }

    logger.lifecycle("Refreshing IFED packages from source: $REFRESH_PACKAGES")
    for (pkg in REFRESH_PACKAGES) {
      exec(pip, "install", "-q", "--no-deps", "--force-reinstall", pythonPkgDir.resolve(pkg).absolutePath)
    }
    logger.lifecycle("PyTorch test venv ready")
  }

  private fun findSystemPython(): String {
    for (candidate in listOf("python3", "python")) {
      try {
        val proc = ProcessBuilder(candidate, "--version").redirectErrorStream(true).start()
        val version = proc.inputStream.bufferedReader().readText().trim()
        if (proc.waitFor() == 0 && version.startsWith("Python 3.")) return candidate
      } catch (_: Exception) { }
    }
    throw IllegalStateException("Python 3 not found. Please install Python 3.10 or later.")
  }

  private fun exec(vararg command: String) {
    val proc = ProcessBuilder(*command).redirectErrorStream(true).start()
    val output = proc.inputStream.bufferedReader().readText()
    val exitCode = proc.waitFor()
    if (exitCode != 0) {
      throw IllegalStateException("Command failed: ${command.toList()}\n$output")
    }
  }
}
