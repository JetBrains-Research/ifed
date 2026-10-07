package org.jetbrains.ifed.tool

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.ifed.common.std.deleteRecursivelyNoFollow
import org.jetbrains.ifed.engine.pytorch.server.PytorchTaskEnvironment
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText

internal suspend fun prepareSimulationPytorchVenv(venvDir: Path) {
  // A linked environment belongs to its producer, not the simulator.
  if (Files.isSymbolicLink(venvDir)) {
    require(Files.isExecutable(venvDir.resolve("bin/python"))) {
      "Linked executor environment has no executable Python interpreter: $venvDir"
    }
    return
  }
  venvDir.parent.createDirectories()
  val projectDir = withContext(Dispatchers.IO) { Files.createTempDirectory("ifed-pytorch-executor-") }
  try {
    val pyproject = PytorchTaskEnvironment::class.java
      .getResourceAsStream("/pyproject.toml")
      ?.bufferedReader()
      ?.use { it.readText() }
      ?: error("pyproject.toml not found in engine:pytorch:server resources")
    projectDir.resolve("pyproject.toml").writeText(pyproject)
    Shell.run(
      listOf("uv", "sync", "--inexact", "--project", projectDir.toString(), "--no-install-project"),
      env = mapOf("UV_PROJECT_ENVIRONMENT" to venvDir.toAbsolutePath().toString()),
    )
  } finally {
    deleteRecursivelyNoFollow(projectDir)
  }
}
