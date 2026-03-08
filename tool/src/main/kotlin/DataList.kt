package org.jetbrains.ifed.tool

import kotlinx.cli.ArgType
import kotlinx.cli.ExperimentalCli
import kotlinx.cli.Subcommand
import kotlinx.cli.required
import org.jetbrains.ifed.dataset.api.DatasetMetadata
import org.jetbrains.ifed.dataset.chronicleQueue.ChronicleQueueDatasetStorage
import org.jetbrains.ifed.dataset.chronicleQueue.ChronicleQueueDatasetStorageContext
import java.nio.file.Path

@OptIn(ExperimentalCli::class)
class DataList : Subcommand("list", "List datasets in a store") {
  private val store by option(
    ArgType.String,
    fullName = "store",
    description = "Dataset store directory",
  ).required()

  override fun execute() {
    val storePath = Path.of(store)
    val datasets = listDatasets(storePath)

    if (datasets.isEmpty()) {
      println("No datasets found in ${storePath.toAbsolutePath()}")
      return
    }

    val absStore = storePath.toAbsolutePath()
    val nameWidth = maxOf(datasets.maxOf { it.id.name.length }, 4)
    val versionWidth = maxOf(datasets.maxOf { it.id.version.length }, 7)
    val paths = datasets.map { absStore.resolve(it.id.name).resolve(it.id.version).toString() }
    val pathWidth = maxOf(paths.maxOf { it.length }, 4)
    val header = "%-${nameWidth}s  %-${versionWidth}s  %-${pathWidth}s  %s".format("NAME", "VERSION", "PATH", "FIELDS")
    println(header)
    println("-".repeat(header.length))
    for ((i, ds) in datasets.withIndex()) {
      val fieldsStr = ds.fields.entries.joinToString(", ") { "${it.key}: ${it.value}" }
      println("%-${nameWidth}s  %-${versionWidth}s  %-${pathWidth}s  %s".format(ds.id.name, ds.id.version, paths[i], fieldsStr))
    }
  }
}

internal fun listDatasets(storePath: Path): List<DatasetMetadata> {
  val ctx = ChronicleQueueDatasetStorageContext(datastoreDir = storePath)
  return ChronicleQueueDatasetStorage(ctx).use { it.list() }
}
