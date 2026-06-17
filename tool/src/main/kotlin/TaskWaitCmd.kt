package org.jetbrains.ifed.tool

import kotlinx.cli.ArgType
import kotlinx.cli.ExperimentalCli
import kotlinx.cli.default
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
import kotlin.io.path.createDirectories

@OptIn(ExperimentalCli::class)
class TaskWaitCmd : BaseCommand("wait", "Wait for federated compute task result") {
  companion object {
    private val log: Logger = LoggerFactory.getLogger(TaskWaitCmd::class.java)

    private const val MAX_POLL_RETRIES = 5

    suspend fun waitForTask(
      taskId: String,
      driver: DriverApi,
      output: String,
      storageOverride: ArtifactStorageSpec?,
      screen: TaskRunningScreen,
      plan: TaskPlan? = null,
    ) {
      var status = driver.getTaskStatus(taskId)
      screen.render(status)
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
        screen.render(status)
      }
      screen.finalize(status)

      if (status.error != null) {
        throw RuntimeException("Task failed: ${status.error}")
      }

      val result = status.result ?: throw RuntimeException("Task result is missing")
      val outDir = Path.of(output).absolute()
      outDir.createDirectories()
      val statePath = outDir.resolve("result.state")
      log.info("Fetching result to {}", outDir)
      createArtifactStorage(result.storage.withOverride(storageOverride)).use { storage ->
        storage.download(result.targetState, statePath)
      }
      plan?.export(statePath, outDir)
      screen.setResultPath(output)
    }
  }

  val taskId by argument(ArgType.String, fullName = "task-id")
  private val output by option(
    ArgType.String,
    fullName = "out",
    description = "path to result file",
  )
  private val plain by option(
    ArgType.Boolean,
    fullName = "plain",
    description = "plain (non-TUI) output",
  ).default(false)

  @OptIn(ExperimentalAtomicApi::class)
  override fun execute(): Unit = runBlocking {
    val outDir = output ?: taskId
    val storageOverride = parseStorageFromEnv()
    TaskRunningScreen(plain = plain).use { screen ->
      screen.taskCreated(taskId, taskUrl = null)
      waitForTask(taskId, driver, outDir, storageOverride, screen)
    }
  }
}
