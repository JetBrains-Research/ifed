package org.jetbrains.ifed.tool

import kotlinx.cli.ArgType
import kotlinx.cli.ExperimentalCli
import kotlinx.coroutines.runBlocking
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

  @OptIn(ExperimentalAtomicApi::class)
  override fun execute() = runBlocking {
    val status = driver.getTaskStatus(taskId)
    if (status.error != null) {
      log.error("Task failed: {}", status.error)
    } else if (status.result != null) {
      log.info("Task completed successfully: {}", status.result!!.targetState)
    } else {
      val progress = status.progress
      if (progress != null) {
        println(progress.displayLine())
      } else {
        log.info("Task is running")
      }
    }
  }
}
