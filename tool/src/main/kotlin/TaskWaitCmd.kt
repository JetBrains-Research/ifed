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
import org.jetbrains.ifed.driver.api.http.displayLine
import org.jetbrains.ifed.driver.api.http.isFinished
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.nio.file.Path
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.io.path.absolute

@OptIn(ExperimentalCli::class)
class TaskWaitCmd : BaseCommand("wait", "Wait for federated compute task result") {
  companion object {
    private val log: Logger = LoggerFactory.getLogger(TaskWaitCmd::class.java)

    private const val MAX_POLL_RETRIES = 5

    suspend fun waitForTask(taskId: String, driver: DriverApi, output: String, storageOverride: ArtifactStorageSpec?) {
      println("Waiting for task completion...")
      var status = driver.getTaskStatus(taskId)
      var consecutiveErrors = 0
      while (!status.isFinished()) {
        delay(1000)
        try {
          status = driver.getTaskStatus(taskId)
          consecutiveErrors = 0
        } catch (e: Exception) {
          consecutiveErrors++
          if (consecutiveErrors >= MAX_POLL_RETRIES) throw e
          log.warn("Poll failed (attempt $consecutiveErrors/$MAX_POLL_RETRIES): ${e.message}")
          delay(2000L * consecutiveErrors)
        }
        val progress = status.progress
        if (progress != null) {
          print("\r\u001B[K${progress.displayLine()}")
        }
      }
      val finalProgress = status.progress
      if (finalProgress != null) {
        print("\r\u001B[K${finalProgress.displayLine()}")
      }
      println()

      if (status.error != null) {
        throw RuntimeException("Task failed: ${status.error}")
      }

      val result = status.result ?: throw RuntimeException("Task result is missing")
      println("Task completed")
      log.info("Fetching result to {}", output)
      createArtifactStorage(result.storage.withOverride(storageOverride)).use { storage ->
        storage.download(result.targetState, Path.of(output).absolute())
      }
      println("Result: $output")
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
    val outPath = output ?: "${taskId}.state"
    val storageOverride = parseStorageFromEnv()
    waitForTask(taskId, driver, outPath, storageOverride)
  }
}
