package org.jetbrains.ifed.tool

import kotlinx.cli.ArgType
import kotlinx.cli.ExperimentalCli
import kotlinx.cli.Subcommand
import kotlinx.coroutines.runBlocking
import org.jetbrains.ifed.dataset.api.DatasetMetadata
import org.jetbrains.ifed.dataset.chronicleQueue.ChronicleQueueDatasetStorage
import org.jetbrains.ifed.dataset.chronicleQueue.ChronicleQueueDatasetStorageContext
import org.jetbrains.ifed.dataset.chronicleQueue.load
import java.nio.file.Path
import kotlin.io.path.exists

@OptIn(ExperimentalCli::class)
class DataReadCmd : Subcommand("read", "Read and print dataset records") {
  private val path by argument(
    ArgType.String,
    fullName = "path",
    description = "Path to dataset version directory",
  )

  private val limit by option(
    ArgType.Int,
    fullName = "limit",
    shortName = "n",
    description = "Maximum number of records to print (default: 100)",
  )

  override fun execute() {
    runBlocking {
      readDataset(Path.of(path), limit ?: 100)
    }
  }
}

internal suspend fun readDataset(versionDir: Path, limit: Int) {
  val metaPath = versionDir.resolve(".meta")
  require(metaPath.exists()) { "No .meta file found at $metaPath" }
  val metadata = DatasetMetadata.load(metaPath)
  val storePath = versionDir.parent?.parent
    ?: error("Cannot determine store path from $versionDir")
  val ctx = ChronicleQueueDatasetStorageContext(datastoreDir = storePath)
  ChronicleQueueDatasetStorage(ctx).use { storage ->
    storage.openToRead(metadata.id).use { reader ->
      val fieldNames = metadata.fields.keys.toList()
      val collected = reader.iterate().take(limit).toList()

      if (collected.isEmpty()) {
        println("No records found")
        return
      }

      val maxNameLen = fieldNames.maxOf { it.length }
      for ((index, record) in collected.withIndex()) {
        if (index > 0) println()
        println("Record ${index + 1}:")
        for (name in fieldNames) {
          val value = record.fields[name]?.toString() ?: "null"
          println("  %-${maxNameLen}s  %s".format(name, value))
        }
      }
      println()
      println("${collected.size} record(s)")
    }
  }
}
