package org.jetbrains.ifed.engine.pytorch.server

import org.slf4j.LoggerFactory
import java.nio.file.Path
import kotlin.io.path.exists

object PytorchVenv {
  private val log = LoggerFactory.getLogger(PytorchVenv::class.java)
  private val REQUIRED_PACKAGES = listOf("torch>=2.0", "safetensors>=0.4", "pyyaml>=6.0", "packaging", "numpy")

  @Synchronized
  fun setup(venvDir: Path): Path {
    val python = venvDir.resolve("bin/python")
    if (python.exists()) return venvDir
    log.info("Creating PyTorch venv at {}", venvDir)
    val systemPython = findSystemPython()
    exec(systemPython, "-m", "venv", venvDir.toString())
    log.info("Installing packages: {}", REQUIRED_PACKAGES)
    exec(python.toString(), "-m", "pip", "install", "-q", *REQUIRED_PACKAGES.toTypedArray())
    log.info("PyTorch venv ready at {}", venvDir)
    return venvDir
  }

  private fun findSystemPython(): String {
    for (candidate in listOf("python3", "python")) {
      try {
        val version = exec(candidate, "--version").trim()
        if (version.startsWith("Python 3.")) return candidate
      } catch (_: Exception) {
      }
    }
    error("Python 3 not found. Please install Python 3.10 or later.")
  }

  private fun exec(vararg command: String): String {
    val proc = ProcessBuilder(*command).redirectErrorStream(true).start()
    val output = proc.inputStream.bufferedReader().readText()
    check(proc.waitFor() == 0) { "Command failed: ${command.toList()}\n$output" }
    return output
  }
}
