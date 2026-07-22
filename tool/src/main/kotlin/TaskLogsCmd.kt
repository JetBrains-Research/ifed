package org.jetbrains.ifed.tool

import com.google.cloud.logging.Logging
import com.google.cloud.logging.LoggingOptions
import com.google.cloud.logging.Severity
import kotlinx.cli.ArgType
import kotlinx.cli.ExperimentalCli
import kotlinx.cli.Subcommand
import kotlinx.cli.default
import org.jetbrains.ifed.driver.api.http.InvalidTaskIdException
import org.jetbrains.ifed.driver.api.http.validateTaskId
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

@OptIn(ExperimentalCli::class)
class TaskLogsCmd : Subcommand("logs", "View agent logs for a federated task from Cloud Logging") {
  private val taskId by argument(ArgType.String, fullName = "task-id")

  private val project by option(
    ArgType.String,
    fullName = "project",
    description = "GCP project ID"
  )

  private val follow by option(
    ArgType.Boolean,
    fullName = "follow",
    shortName = "f",
    description = "Follow logs (poll every 5s)"
  ).default(false)

  private val since by option(
    ArgType.String,
    fullName = "since",
    description = "How far back to look (e.g. 1h, 30m, 2d)"
  ).default("1h")

  private val limit by option(
    ArgType.Int,
    fullName = "limit",
    description = "Maximum number of log entries"
  ).default(200)

  private val formatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS")
    .withZone(ZoneId.systemDefault())

  override fun execute() {
    try {
      validateTaskId(taskId)
    } catch (e: InvalidTaskIdException) {
      System.err.println("Invalid task-id: ${e.message}")
      return
    }

    val gcpProject = project
      ?: System.getenv("GOOGLE_CLOUD_PROJECT")
      ?: System.getenv("GCLOUD_PROJECT")
      ?: gcloudConfigProject()
    if (gcpProject == null) {
      System.err.println("GCP project is required. Use --project, set GOOGLE_CLOUD_PROJECT, or configure gcloud.")
      return
    }

    val logging = try {
      LoggingOptions.newBuilder()
        .setProjectId(gcpProject)
        .build()
        .service
    } catch (e: Exception) {
      System.err.println("Failed to initialize Cloud Logging client: ${e.message}")
      return
    }

    try {
      val sinceTimestamp = parseSince(since)
      var lastTimestamp = sinceTimestamp

      val filter = buildFilter(gcpProject, sinceTimestamp)
      val entries = try {
        fetchEntries(logging, filter)
      } catch (e: Exception) {
        if (isPermissionDenied(e)) {
          printPermissionHelp(gcpProject)
          return
        }
        throw e
      }

      var printed = 0
      for (entry in entries) {
        if (printed >= limit) break
        printEntry(entry)
        printed++
        val ts = entry.timestamp
        if (ts != null && ts > lastTimestamp) {
          lastTimestamp = ts
        }
      }

      if (follow) {
        while (true) {
          Thread.sleep(5000)
          val followFilter = buildFilter(gcpProject, lastTimestamp + 1)
          val newEntries = try {
            fetchEntries(logging, followFilter)
          } catch (e: Exception) {
            System.err.println("Error polling logs: ${e.message}")
            continue
          }
          for (entry in newEntries) {
            printEntry(entry)
            val ts = entry.timestamp
            if (ts != null && ts > lastTimestamp) {
              lastTimestamp = ts
            }
          }
        }
      }
    } finally {
      logging.close()
    }
  }

  private fun buildFilter(gcpProject: String, sinceTimestamp: Long): String {
    val sinceRfc = Instant.ofEpochMilli(sinceTimestamp).toString()
    val sanitizedTaskId = taskId.replace("\\", "\\\\").replace("\"", "\\\"")
    return """jsonPayload.taskId = "$sanitizedTaskId" AND jsonPayload.logger_name = "agent.logs" AND timestamp >= "$sinceRfc""""
  }

  private fun fetchEntries(logging: Logging, filter: String): List<LogEntryView> {
    val page = logging.listLogEntries(
      Logging.EntryListOption.filter(filter),
      Logging.EntryListOption.sortOrder(Logging.SortingField.TIMESTAMP, Logging.SortingOrder.ASCENDING),
      Logging.EntryListOption.pageSize(limit),
    )

    return page.iterateAll().map { entry ->
      val payload = entry.getPayload<com.google.cloud.logging.Payload.JsonPayload>()
      val data = payload.dataAsMap
      LogEntryView(
        timestamp = entry.timestamp,
        level = entry.severity?.name ?: data["severity"]?.toString() ?: "INFO",
        agentId = data["agentId"]?.toString() ?: "",
        message = data["message"]?.toString() ?: "",
        taskId = data["taskId"]?.toString() ?: "",
        population = data["population"]?.toString() ?: "",
        iterationId = data["iterationId"]?.toString() ?: "",
        agentLogger = data["agentLogger"]?.toString() ?: "",
      )
    }.toList()
  }

  private fun printEntry(entry: LogEntryView) {
    val time = if (entry.timestamp != null) formatter.format(Instant.ofEpochMilli(entry.timestamp)) else "?"
    val agent = if (entry.agentId.isNotEmpty()) "agent=${entry.agentId}" else ""
    val iter = if (entry.iterationId.isNotEmpty()) "iter=${entry.iterationId}" else ""
    val prefix = listOf(agent, iter).filter { it.isNotEmpty() }.joinToString(" ")
    println("[$time] [${entry.level}] $prefix ${entry.message}")
  }

  private fun parseSince(since: String): Long {
    val now = System.currentTimeMillis()
    val regex = Regex("""(\d+)([smhd])""")
    val match = regex.matchEntire(since) ?: error("Invalid --since format: $since (expected e.g. 1h, 30m, 2d)")
    val amount = match.groupValues[1].toLong()
    val millis = when (match.groupValues[2]) {
      "s" -> amount * 1000
      "m" -> amount * 60 * 1000
      "h" -> amount * 3600 * 1000
      "d" -> amount * 86400 * 1000
      else -> error("Invalid time unit")
    }
    return now - millis
  }

  private fun isPermissionDenied(e: Exception): Boolean =
    e is com.google.api.gax.rpc.PermissionDeniedException ||
      e.cause is com.google.api.gax.rpc.PermissionDeniedException ||
      e.message?.contains("403") == true

  private fun printPermissionHelp(gcpProject: String) {
    System.err.println("Permission denied accessing Cloud Logging.")
    System.err.println("Grant the logging.viewer role:")
    System.err.println("  gcloud projects add-iam-policy-binding $gcpProject \\")
    System.err.println("    --member=\"user:\$(gcloud auth list --filter=status:ACTIVE --format='value(account)')\" \\")
    System.err.println("    --role=\"roles/logging.viewer\"")
  }

  private fun gcloudConfigProject(): String? = try {
    val process = ProcessBuilder("gcloud", "config", "get-value", "project")
      .redirectErrorStream(true)
      .start()
    val output = process.inputStream.bufferedReader().readText().trim()
    process.waitFor()
    output.takeIf { it.isNotBlank() && process.exitValue() == 0 }
  } catch (_: Exception) {
    null
  }

  private data class LogEntryView(
    val timestamp: Long?,
    val level: String,
    val agentId: String,
    val message: String,
    val taskId: String,
    val population: String,
    val iterationId: String,
    val agentLogger: String,
  )
}
