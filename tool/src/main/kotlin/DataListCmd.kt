package org.jetbrains.ifed.tool

import kotlinx.cli.ArgType
import kotlinx.cli.ExperimentalCli
import kotlinx.cli.Subcommand
import kotlinx.coroutines.runBlocking
import org.jetbrains.ifed.dataset.api.DatasetMetadata
import org.jetbrains.ifed.dataset.chronicleQueue.ChronicleQueueDatasetStorage
import org.jetbrains.ifed.dataset.chronicleQueue.ChronicleQueueDatasetStorageContext
import java.nio.file.Path

@OptIn(ExperimentalCli::class)
class DataListCmd : Subcommand("list", "List datasets in a store") {
  private val store by argument(
    ArgType.String,
    fullName = "store",
    description = "Dataset store directory",
  )

  override fun execute() = runBlocking {
    val storePath = Path.of(store)
    val ctx = ChronicleQueueDatasetStorageContext(datastoreDir = storePath)
    val datasets = ChronicleQueueDatasetStorage(ctx).use { it.list() }

    if (datasets.isEmpty()) {
      println("No datasets found in ${storePath.toAbsolutePath()}")
      return@runBlocking
    }

    val cwd = Path.of("").toAbsolutePath()
    val counts = ChronicleQueueDatasetStorage(ctx).use { storage ->
      datasets.map { ds -> storage.openToRead(ds.id).use { it.count() } }
    }
    val nameWidth = maxOf(datasets.maxOf { it.id.name.length }, 4)
    val versionWidth = maxOf(datasets.maxOf { it.id.version.length }, 7)
    val countWidth = maxOf(counts.maxOf { it.toString().length }, 5)
    val paths = datasets.map { cwd.relativize(storePath.toAbsolutePath().resolve(it.id.name).resolve(it.id.version)).toString() }
    val pathWidth = maxOf(paths.maxOf { it.length }, 4)
    val header = "%-${nameWidth}s  %-${versionWidth}s  %-${countWidth}s  %-${pathWidth}s  %s".format("NAME", "VERSION", "ROWS", "PATH", "FIELDS")
    println(header)
    println("-".repeat(header.length))
    for ((i, ds) in datasets.withIndex()) {
      val fieldsStr = ds.fields.entries.joinToString(", ") { "${it.key}: ${it.value.removePrefix("kotlin.")}" }
      println(
        "%-${nameWidth}s  %-${versionWidth}s  %-${countWidth}s  %-${pathWidth}s  %s".format(
          ds.id.name,
          ds.id.version,
          counts[i],
          paths[i],
          fieldsStr
        )
      )
    }
  }
}

internal fun listDatasets(storePath: Path): List<DatasetMetadata> {
  val ctx = ChronicleQueueDatasetStorageContext(datastoreDir = storePath)
  return ChronicleQueueDatasetStorage(ctx).use { it.list() }
}
