package org.jetbrains.ifed.tool

import io.ktor.client.plugins.*
import kotlinx.cli.ArgType
import kotlinx.cli.ExperimentalCli
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.jetbrains.ifed.artifactStorage.factory.createArtifactStorage
import org.jetbrains.ifed.driver.api.http.isFinished
import org.jetbrains.ifed.driver.client.DriverClient
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.io.File
import kotlin.concurrent.atomics.ExperimentalAtomicApi

@OptIn(ExperimentalCli::class)
class Wait : BaseCommand("wait", "Wait for federated compute task result") {
  companion object {
    val log: Logger = LoggerFactory.getLogger(Wait::class.java)

    suspend fun waitForTask(
      taskId: String,
      driver: DriverClient,
      resultPath: String?,
      intervalMillis: Long = 1_000,
      timeoutMillis: Long? = null,
    ) {
      val start = System.currentTimeMillis()
      var attempt = 0L
      var status = try {
        driver.getTaskStatus(taskId)
      } catch (e: ResponseException) {
        val msg = "Failed to get task status for $taskId: ${e.response.status} ${e.message}"
        log.error(msg, e)
        return
      } catch (e: Exception) {
        log.error("Failed to get task status for {}: {}", taskId, e.message, e)
        return
      }

      while (!status.isFinished()) {
        // timeout check
        if (timeoutMillis != null && System.currentTimeMillis() - start > timeoutMillis) {
          log.error("Timeout while waiting for task {} after {} ms", taskId, timeoutMillis)
          return
        }

        attempt++
        if (attempt % 10L == 0L) {
          log.info("Waiting for task {}... ({}s)", taskId, (System.currentTimeMillis() - start) / 1000)
        }

        delay(intervalMillis)
        try {
          status = driver.getTaskStatus(status.taskId)
        } catch (e: ResponseException) {
          val msg = "Failed to get task status for ${status.taskId}: ${e.response.status} ${e.message}"
          log.error(msg, e)
          return
        } catch (e: Exception) {
          log.error("Failed to get task status for {}: {}", status.taskId, e.message, e)
          return
        }
      }

      if (status.error != null) {
        log.error("Task failed: {}", status.error)
        return
      }

      log.info("TASK: {}", status)
      val storage = createArtifactStorage(status.result!!.storage)
      val resultUri = storage.readAccess(status.result!!.targetCheckpoint)
      log.info("Task completed successfully: {}", resultUri.target)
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

  // Polling interval in milliseconds
  val interval by option(
    ArgType.Int,
    fullName = "interval",
    description = "Polling interval in milliseconds"
  )

  // Timeout in seconds
  val timeout by option(
    ArgType.Int,
    fullName = "timeout",
    description = "Timeout in seconds (no timeout by default)"
  )

  @OptIn(ExperimentalAtomicApi::class)
  override fun execute(): Unit = runBlocking {
    val intervalMs = (interval ?: 1000).toLong().coerceAtLeast(100)
    val timeoutMs = timeout?.let { it.toLong().coerceAtLeast(1) * 1000 }
    waitForTask(taskId, driver, resultPath, intervalMs, timeoutMs)
  }
}
