package org.jetbrains.ifed.tool

import kotlinx.cli.ArgType
import kotlinx.cli.ExperimentalCli
import kotlinx.cli.Subcommand
import kotlinx.cli.default
import java.nio.file.Path

@OptIn(ExperimentalCli::class)
class TaskInitCmd : Subcommand("init", "Set up a pytorch task's Python environment from its pyproject.toml") {
  private val taskDir by argument(
    ArgType.String,
    fullName = "task-dir",
    description = "Directory containing pyproject.toml",
  )

  private val global by option(
    ArgType.Boolean,
    fullName = "global",
    description = "Use shared ~/.ifed/pytorch/venv and symlink <task-dir>/.venv to it (default: per-project local venv)",
  ).default(false)

  override fun execute() {
    PytorchVenvSetup.init(Path.of(taskDir), global)
  }
}
