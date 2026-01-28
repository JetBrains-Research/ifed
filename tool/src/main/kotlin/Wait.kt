package org.jetbrains.ifed.tool

import kotlinx.cli.ArgType
import kotlinx.cli.ExperimentalCli
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.artifactStorage.factory.createArtifactStorage
import org.jetbrains.ifed.artifactStorage.gcp.client.GcsStorageProvider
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

    suspend fun waitForTask(
      taskId: String,
      driver: DriverApi,
      storageSpec: ArtifactStorageSpec,
      output: String,
    ) {
      GcsStorageProvider.register()
      log.info("Waiting for task completion...")
      var status = driver.getTaskStatus(taskId)
      while (!status.isFinished()) {
        status = driver.getTaskStatus(taskId)
        delay(1000)
      }

      if (status.error != null) {
        throw RuntimeException("Task failed: ${status.error}")
      }

      val storage = createArtifactStorage(storageSpec)
      log.info("Task completed successfully")
      log.info("Fetching result...")
      storage.download(status.result!!.targetState, Path.of(output).absolute())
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
    val storageSpec = driver.getStorageConfig()
    val outPath = output ?: "${taskId}.state"
    waitForTask(taskId, driver, storageSpec, outPath)
  }
}
