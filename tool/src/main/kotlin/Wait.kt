package org.jetbrains.ifed.tool

import kotlinx.cli.ArgType
import kotlinx.cli.ExperimentalCli
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorage
import org.jetbrains.ifed.driver.api.FederatedTaskStatus
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.io.File
import kotlin.concurrent.atomics.ExperimentalAtomicApi

fun FederatedTaskStatus.isFinished() = this.result != null || this.error != null

@OptIn(ExperimentalCli::class)
class Wait : BaseCommand("wait", "Wait for federated compute task result") {
  companion object {
    val log: Logger = LoggerFactory.getLogger(Wait::class.java)

    fun waitForTask(taskId: String, driver: DriverClient, storage: ArtifactStorage, resultPath: String?) = runBlocking {
      var status = driver.getTaskStatus(taskId)
      while (!status.isFinished()) {
        delay(1000)
        status = driver.getTaskStatus(status.taskId)
      }

      if (status.error != null) {
        log.error("Task failed: {}", status.error)
      } else {
        val resultUri = storage.readAccess(status.result!!.targetCheckpoint)
        log.info("Task completed successfully: {}", resultUri.target)
      }

      val statusResult = status.result
      if (resultPath != null && statusResult != null) {
        val content = storage.read(statusResult.targetCheckpoint)
        withContext(Dispatchers.IO) {
          File(resultPath).writeBytes(content.toByteArray())
        }

        log.info("Result written to {}", resultPath)
      }
    }
  }

  val taskId by argument(ArgType.String, fullName = "task-id")
  val resultPath by option(
    ArgType.String,
    fullName = "dump",
    description = "Path to the result file"
  )

  @OptIn(ExperimentalAtomicApi::class)
  override fun execute(): Unit = waitForTask(taskId, driver, storage, resultPath)
}
