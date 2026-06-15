package buildsrc.convention

import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.TaskAction

/**
 * Gradle task that creates a Python venv and installs PyTorch dependencies.
 * Registered once in the root build via the convention plugin and shared
 * across all test tasks that need it via `dependsOn` + system property.
 */
abstract class SetupPytorchVenv : DefaultTask() {
  companion object {
    val REQUIRED_PACKAGES = listOf("torch>=2.0", "safetensors>=0.4", "pyyaml>=6.0", "packaging", "numpy")
    val IFED_PACKAGES = listOf("sdk", "native", "compiler", "server")
    val IFED_IMPORTS = listOf("ifed", "ifed_native", "ifed_compiler", "ifed_server")
  }

  @get:OutputDirectory
  abstract val venvDir: DirectoryProperty

  // Captured at configuration time; touching `project` in the action is illegal under the configuration cache.
  @get:Internal
  abstract val pythonPackagesDir: DirectoryProperty

  init {
    outputs.upToDateWhen { venvComplete(venvDir.get().asFile) }
  }

  @TaskAction
  fun setup() {
    val dir = venvDir.get().asFile
    if (venvComplete(dir)) return
    // A half-built venv (python present, packages missing) must be rebuilt:
    // leaving it would make every future run no-op against a broken venv.
    if (dir.exists()) dir.deleteRecursively()

    val python = findSystemPython()
    logger.lifecycle("Creating PyTorch test venv at $dir")
    exec(python, "-m", "venv", dir.absolutePath)
    logger.lifecycle("Installing packages: $REQUIRED_PACKAGES")
    exec(dir.resolve("bin/pip").absolutePath, "install", "-q", *REQUIRED_PACKAGES.toTypedArray())

    val compilerDeps = listOf("jinja2>=3.0", "autoflake>=2.0", "libcst>=1.0")
    exec(dir.resolve("bin/pip").absolutePath, "install", "-q", *compilerDeps.toTypedArray())

    val pythonPkgDir = pythonPackagesDir.get().asFile
    logger.lifecycle("Installing IFED packages: $IFED_PACKAGES")
    for (pkg in IFED_PACKAGES) {
      exec(dir.resolve("bin/pip").absolutePath, "install", "-q", "--no-deps", pythonPkgDir.resolve(pkg).absolutePath)
    }
    logger.lifecycle("PyTorch test venv ready")
  }

  private fun venvComplete(dir: java.io.File): Boolean {
    val python = dir.resolve("bin/python")
    return python.exists()
      && ProcessBuilder(python.absolutePath, "-c", "import ${IFED_IMPORTS.joinToString(", ")}")
        .redirectErrorStream(true).start().waitFor() == 0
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
