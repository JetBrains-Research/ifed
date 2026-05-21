package buildsrc.convention

import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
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
  }

  @get:OutputDirectory
  abstract val venvDir: DirectoryProperty

  init {
    outputs.upToDateWhen { venvDir.get().asFile.resolve("bin/python").exists() }
  }

  @TaskAction
  fun setup() {
    val dir = venvDir.get().asFile
    if (dir.resolve("bin/python").exists()) return

    val python = findSystemPython()
    logger.lifecycle("Creating PyTorch test venv at $dir")
    exec(python, "-m", "venv", dir.absolutePath)
    logger.lifecycle("Installing packages: $REQUIRED_PACKAGES")
    exec(dir.resolve("bin/pip").absolutePath, "install", "-q", *REQUIRED_PACKAGES.toTypedArray())

    val pythonDir = project.rootDir.resolve("engine/pytorch/python")
    val localPackages = listOf("sdk", "compiler")
      .map { pythonDir.resolve(it).absolutePath }
      .filter { java.io.File(it).resolve("pyproject.toml").exists() }
    if (localPackages.isNotEmpty()) {
      logger.lifecycle("Installing local IFED Python packages: $localPackages")
      exec(dir.resolve("bin/pip").absolutePath, "install", "-q", "--no-deps",
        *localPackages.toTypedArray())
      val unwanted = listOf("ifed-pytorch-agent-runtime", "ifed-pytorch-server-runtime", "ifed-pytorch-player")
      for (pkg in unwanted) {
        try { exec(dir.resolve("bin/pip").absolutePath, "uninstall", "-y", pkg) } catch (_: Exception) {}
      }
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
