package org.jetbrains.ifed.tool

import kotlinx.cli.ArgType
import kotlinx.cli.ExperimentalCli
import kotlinx.coroutines.runBlocking
import org.jetbrains.ifed.artifactStorage.factory.createArtifactStorage
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import kotlin.concurrent.atomics.ExperimentalAtomicApi

@OptIn(ExperimentalCli::class)
class Status : BaseCommand("status", "Get federated compute task status") {
  val log: Logger = LoggerFactory.getLogger(Status::class.java)
  val taskId by argument(ArgType.String, fullName = "task-id")

  @OptIn(ExperimentalAtomicApi::class)
  override fun execute() = runBlocking {
    val status = driver.getTaskStatus(taskId)
    if (status.error != null) {
      log.error("Task failed: {}", status.error)
    } else if (status.result != null) {
      val storageConfig = driver.getStorageConfig()
      val storage = createArtifactStorage(storageConfig.external)
      val resultUri = storage.readAccess(status.result!!.targetState)
      log.info("Task completed successfully: {}", resultUri.target)
    } else {
      log.info("Task is running")
    }
  }
}
