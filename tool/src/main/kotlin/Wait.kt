package org.jetbrains.ifed.tool

import kotlinx.cli.ArgType
import kotlinx.cli.ExperimentalCli
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.artifactStorage.api.withOverride
import org.jetbrains.ifed.artifactStorage.factory.createArtifactStorage
import org.jetbrains.ifed.artifactStorage.factory.parseStorageFromEnv
import org.jetbrains.ifed.driver.api.http.DriverApi
import org.jetbrains.ifed.driver.api.http.isFinished
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.nio.file.Path
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.io.path.absolute

@OptIn(ExperimentalCli::class)
class Wait : BaseCommand("wait", "Wait for federated compute task result") {
  companion object {
    val log: Logger = LoggerFactory.getLogger(Wait::class.java)

    suspend fun waitForTask(taskId: String, driver: DriverApi, output: String, storageOverride: ArtifactStorageSpec?) {
      log.info("Waiting for task completion...")
      var status = driver.getTaskStatus(taskId)
      while (!status.isFinished()) {
        status = driver.getTaskStatus(taskId)
        delay(1000)
      }

      if (status.error != null) {
        throw RuntimeException("Task failed: ${status.error}")
      }

      val result = status.result ?: throw RuntimeException("Task result is missing")
      log.info("Task completed successfully")
      log.info("Fetching result...")
      createArtifactStorage(result.storage.withOverride(storageOverride)).use { storage ->
        storage.download(result.targetState, Path.of(output).absolute())
      }
      log.info("Result: $output")
    }
  }

  val taskId by argument(ArgType.String, fullName = "task-id")
  private val output by option(
    ArgType.String,
    fullName = "out",
    description = "path to result file",
  )

  @OptIn(ExperimentalAtomicApi::class)
  override fun execute(): Unit = runBlocking {
    Authenticator.getCredentials()
    val outPath = output ?: "${taskId}.state"
    val storageOverride = parseStorageFromEnv()
    waitForTask(taskId, driver, outPath, storageOverride)
  }
}
