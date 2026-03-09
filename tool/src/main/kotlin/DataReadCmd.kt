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

      val widths = fieldNames.map { name ->
        maxOf(name.length, collected.maxOf { (it.fields[name]?.toString() ?: "null").length })
      }

      val header = fieldNames.mapIndexed { i, name -> "%-${widths[i]}s".format(name) }.joinToString("  ")
      println(header)
      println("-".repeat(header.length))
      for (record in collected) {
        val row = fieldNames.mapIndexed { i, name ->
          "%-${widths[i]}s".format(record.fields[name]?.toString() ?: "null")
        }.joinToString("  ")
        println(row)
      }
      println()
      println("${collected.size} record(s)")
    }
  }
}
