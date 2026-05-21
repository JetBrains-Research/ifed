package org.jetbrains.ifed.tool

import kotlinx.cli.ArgType
import kotlinx.cli.ExperimentalCli
import kotlinx.cli.Subcommand
import kotlinx.cli.default
import kotlinx.coroutines.runBlocking
import org.jetbrains.ifed.engine.api.common.ExecutionEngineType
import org.jetbrains.ifed.engine.pytorch.common.Pyproject
import org.jetbrains.ifed.engine.pytorch.common.PytorchPaths
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.isDirectory
import kotlin.io.path.readText
import kotlin.io.path.writeText

@OptIn(ExperimentalCli::class)
class TaskEnvCmd : Subcommand("env", "Reconcile pyproject.toml and venv with server catalog") {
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
      "Unsupported engine type for ifed task env: $engineType. Currently only PYTORCH is supported."
    }
    val pyprojectPath = dir.resolve("pyproject.toml")
    require(pyprojectPath.toFile().exists()) {
      "pyproject.toml not found in $dir"
    }

    val serverAlias = server
    val serverUrl = resolveServer(serverAlias)

    println("Fetching catalog from $serverUrl ...")
    val catalog = runBlocking { fetchAuthenticatedCatalog(serverUrl) }
    val reconciledContent = Pyproject.reconcile(pyprojectPath.readText(), catalog.pytorch)
    pyprojectPath.writeText(reconciledContent)
    println("Reconciled pyproject.toml with ${catalog.pytorch.size} catalog entries")

    println("Setting up cache venv ...")
    PytorchVenvCache.ensureCache(serverAlias, serverUrl)
    val cacheVenv = PytorchPaths.cacheVenv(serverAlias)
    val shared = PytorchPaths.VENV_DIR
    if (!shared.toFile().exists()) {
      Files.createSymbolicLink(shared, cacheVenv.toAbsolutePath())
    }

    println("Creating task venv at $dir/.venv ...")
    PytorchVenvCache.ensureTaskVenv(dir, cacheVenv, reconciledContent, catalog.pytorch, force = true)
    println("Done.")
    printIdeHints(ExecutionEngineType.PYTORCH, taskDir)
  }
}
