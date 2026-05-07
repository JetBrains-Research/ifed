package org.jetbrains.ifed.tool

import kotlinx.cli.ArgType
import kotlinx.cli.ExperimentalCli
import kotlinx.cli.Subcommand
import org.jetbrains.ifed.engine.api.common.ExecutionEngineType
import java.nio.file.Path
import kotlin.io.path.isDirectory

@OptIn(ExperimentalCli::class)
class TaskInitCmd : Subcommand("init", "Provision the PyTorch venv for a task using the server's catalog") {
  private val taskDir by argument(
    ArgType.String,
    fullName = "task-dir",
    description = "Directory containing pyproject.toml",
  )

  private val server by option(
    ArgType.String,
    fullName = "server",
    description = "IFED server alias or URL (default: prod)",
  )

  override fun execute() {
    val serverAlias = server ?: "prod"
    val resolvedServer = resolveServer(serverAlias)
    val dir = Path.of(taskDir)
    require(dir.isDirectory()) { "Task directory does not exist: $dir" }
    val engineType = TaskPlan.parseEngineType(dir)
    if (engineType != ExecutionEngineType.PYTORCH) {
      error("Unsupported engine type for ifed task init: $engineType. Currently only PYTORCH is supported.")
    }

    PytorchVenvSetup.init(dir, resolvedServer, serverAlias)
    printIdeHints(ExecutionEngineType.PYTORCH, taskDir)
  }
}
