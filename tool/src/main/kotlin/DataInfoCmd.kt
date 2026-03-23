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
class DataInfoCmd : Subcommand("info", "Show dataset version info") {
  private val path by argument(
    ArgType.String,
    fullName = "path",
    description = "Path to dataset version directory",
  )

  override fun execute() {
    runBlocking {
      val (metadata, recordCount) = readDatasetInfo(Path.of(path))
      println("Dataset: ${metadata.id.name}")
      println("Version: ${metadata.id.version}")
      println("Records: $recordCount")
      println("Fields:")
      for ((name, type) in metadata.fields) {
        println("  $name: ${type.removePrefix("kotlin.")}")
      }
      println("Retention:")
      metadata.retention.maxSizeBytes?.let { println("  maxSizeBytes: $it") }
      metadata.retention.maxAge?.let { println("  maxAge: $it") }
      metadata.retention.maxWriteRpm?.let { println("  maxWriteRpm: $it") }
    }
  }
}

internal suspend fun readDatasetInfo(versionDir: Path): Pair<DatasetMetadata, Long> {
  val metaPath = versionDir.resolve(".meta")
  require(metaPath.exists()) { "No .meta file found at $metaPath" }
  val metadata = DatasetMetadata.load(metaPath)
  val storePath = versionDir.parent?.parent
    ?: error("Cannot determine store path from $versionDir")
  val ctx = ChronicleQueueDatasetStorageContext(datastoreDir = storePath)
  val recordCount = ChronicleQueueDatasetStorage(ctx).use { storage ->
    storage.openToRead(metadata.id).use { reader -> reader.count() }
  }
  return metadata to recordCount
}
