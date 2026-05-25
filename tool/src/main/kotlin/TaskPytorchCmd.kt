package org.jetbrains.ifed.tool

import kotlinx.cli.ArgType
import kotlinx.cli.ExperimentalCli
import kotlinx.cli.Subcommand
import kotlinx.coroutines.runBlocking
import org.jetbrains.ifed.common.std.resource
import org.jetbrains.ifed.engine.api.common.ExecutionEngineType
import java.io.File
import java.nio.file.Files
import java.nio.file.Paths

@OptIn(ExperimentalCli::class)
class TaskPytorchCmd : Subcommand("pytorch", "Create new PyTorch federated task") {
  private val taskName by argument(ArgType.String, fullName = "task-name", description = "Name of the task directory")

  override fun execute() = runBlocking {
    scaffoldTask(taskName, ExecutionEngineType.PYTORCH)
  }
}
