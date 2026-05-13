package org.jetbrains.ifed.tool

import kotlinx.cli.ArgType
import kotlinx.cli.ExperimentalCli
import kotlinx.cli.Subcommand
import kotlinx.cli.default
import kotlinx.coroutines.runBlocking
import org.jetbrains.ifed.engine.api.common.ExecutionEngineType
import org.jetbrains.ifed.engine.pytorch.common.Pyproject
import org.jetbrains.ifed.engine.pytorch.common.PytorchPaths
import java.nio.file.Path
import kotlin.io.path.isDirectory
import kotlin.io.path.readText
import kotlin.io.path.writeText

@OptIn(ExperimentalCli::class)
class TaskSyncCmd : Subcommand("sync", "Reconcile pyproject.toml and venv with server catalog") {
  private val taskDir by argument(
    ArgType.String,
    fullName = "task-dir",
    description = "Directory containing pyproject.toml",
  )

  private val server by option(
    ArgType.String,
    fullName = "server",
    shortName = "s",
    description = "Server alias or URL (default: prod)",
  ).default("prod")

  override fun execute() {
    val dir = Path.of(taskDir)
    require(dir.isDirectory()) { "Task directory does not exist: $dir" }
    val engineType = TaskPlan.parseEngineType(dir)
    require(engineType == ExecutionEngineType.PYTORCH) {
      "Unsupported engine type for ifed task sync: $engineType. Currently only PYTORCH is supported."
    }
    val pyprojectPath = dir.resolve("pyproject.toml")
    require(pyprojectPath.toFile().exists()) {
      "pyproject.toml not found in $dir"
    }

    val serverAlias = server
    val serverUrl = resolveServer(serverAlias)

    val catalog = runBlocking { fetchAuthenticatedCatalog(serverUrl) }
    val reconciledContent = Pyproject.reconcile(pyprojectPath.readText(), catalog.pytorch)
    pyprojectPath.writeText(reconciledContent)

    PytorchVenvCache.ensureCache(serverAlias, serverUrl)
    val cacheVenv = PytorchPaths.cacheVenv(serverAlias)
    PytorchVenvCache.ensureToolVenv(cacheVenv)
    PytorchVenvCache.ensureTaskVenv(dir, cacheVenv, reconciledContent, catalog.pytorch)

    printIdeHints(ExecutionEngineType.PYTORCH, taskDir)
  }
}
