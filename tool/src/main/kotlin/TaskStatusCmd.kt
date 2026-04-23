package org.jetbrains.ifed.tool

import kotlinx.cli.ArgType
import kotlinx.cli.ExperimentalCli
import kotlinx.cli.default
import kotlinx.coroutines.runBlocking
import org.jetbrains.ifed.assigner.api.http.TaskErrorStats
import org.jetbrains.ifed.driver.api.http.displayLine
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import kotlin.concurrent.atomics.ExperimentalAtomicApi

@OptIn(ExperimentalCli::class)
class TaskStatusCmd : BaseCommand("status", "Get federated compute task status") {
  companion object {
    private val log: Logger = LoggerFactory.getLogger(TaskStatusCmd::class.java)
  }

  val taskId by argument(ArgType.String, fullName = "task-id")
  private val plain by option(
    ArgType.Boolean,
    fullName = "plain",
    description = "plain (non-TUI) output",
  ).default(false)

  @OptIn(ExperimentalAtomicApi::class)
  override fun execute() = runBlocking {
    val status = driver.getTaskStatus(taskId)
    if (status.error != null) {
      println("FAILED: ${status.error}")
    } else if (status.result != null) {
      println("COMPLETED")
      log.error("Task failed: {}", status.error)
      printErrorSummary(status.errors)
    } else if (status.result != null) {
      log.info("Task completed successfully: {}", status.result!!.targetState)
      printErrorSummary(status.errors)
    } else {
      val progress = status.progress
      if (progress != null) {
        println(progress.displayLine())
      } else {
        println("RUNNING")
      }
      val errors = status.errors
      if (errors != null && errors.totalReports > 0) {
        println("errors: total=${errors.totalReports} agents=${errors.totalFailedAgents}")
      }
    }
  }

  private fun printErrorSummary(errors: TaskErrorStats?) {
    if (errors == null) return
    renderPlainErrorSummary(errors, topN = 10, messageMax = 120) { println(it) }
  }
}
