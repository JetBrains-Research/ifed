package org.jetbrains.ifed.tool

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import kotlinx.cli.ArgType
import kotlinx.cli.ExperimentalCli
import kotlinx.cli.Subcommand
import kotlinx.cli.default
import kotlinx.coroutines.runBlocking
import org.jetbrains.ifed.agent.hive.ResolvedDataset
import org.jetbrains.ifed.agent.hive.resolveDatasetRecords
import org.jetbrains.ifed.dataset.api.DatasetIdentity
import org.jetbrains.ifed.dataset.api.DatasetMetadata
import org.jetbrains.ifed.dataset.api.DatasetRecord
import org.jetbrains.ifed.dataset.api.RetentionPolicy
import org.jetbrains.ifed.dataset.chronicleQueue.ChronicleQueueDatasetStorage
import org.jetbrains.ifed.dataset.chronicleQueue.ChronicleQueueDatasetStorageContext
import org.jetbrains.ifed.dataset.chronicleQueue.save
import org.jetbrains.ifed.dataset.common.DatasetYamlSpec
import org.jetbrains.ifed.dataset.common.canonicalTypeName
import java.io.File
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.time.Duration.Companion.hours

private val FIELD_NAME_PATTERN = Regex("^[a-zA-Z_][a-zA-Z0-9_]{0,63}$")

@OptIn(ExperimentalCli::class)
class DataStoreCmd : Subcommand("store", "Create datastore from dataset YAML") {
  private val yamlPath by argument(
    ArgType.String,
    fullName = "yaml",
    description = "Path to datasets YAML file (e.g. datastore.yaml)",
  )

  private val storeDir by option(
    ArgType.String,
    fullName = "store",
    shortName = "s",
    description = "Dataset store directory (default: derived from YAML filename)",
  )

  private val force by option(
    ArgType.Boolean,
    fullName = "force",
    description = "Overwrite existing store directory",
  ).default(false)

  override fun execute() {
    val yamlFile = File(yamlPath)
    require(yamlFile.exists()) { "YAML file not found: $yamlPath" }

    val storePath = if (storeDir != null) {
      Path.of(storeDir!!)
    } else {
      Path.of(yamlFile.nameWithoutExtension)
    }

    if (storePath.toFile().exists()) {
      if (force) {
        storePath.toFile().deleteRecursively()
      } else {
        error("Store directory already exists: ${storePath.toAbsolutePath()}. Use --force to replace it.")
      }
    }

    val specs = parseDatasetYaml(yamlFile)
    specs.forEach { spec ->
      val resolved = resolveDataset(spec)
      val metadata = createDataset(spec, resolved.schema, resolved.records, storePath)
      println("Dataset created:")
      println("  name:    ${metadata.id.name}")
      println("  version: ${metadata.id.version}")
      println("  fields:  ${metadata.fields.mapValues { (_, v) -> v.removePrefix("kotlin.") }}")
    }
    println("Store: ${storePath.toAbsolutePath()}")
  }
}

internal fun parseDatasetYaml(yamlFile: File): List<DatasetYamlSpec> {
  val yaml = ObjectMapper(YAMLFactory()).registerKotlinModule()
  val tree = yaml.readTree(yamlFile)
  return if (tree.isArray) {
    yaml.readValue(
      yamlFile,
      yaml.typeFactory.constructCollectionType(List::class.java, DatasetYamlSpec::class.java)
    )
  } else {
    listOf(yaml.treeToValue(tree, DatasetYamlSpec::class.java))
  }
}

/**
 * Resolves records for a dataset spec from values, path, or url sources.
 * Falls back to an empty list if no source is specified (metadata-only dataset).
 */
internal fun resolveDataset(spec: DatasetYamlSpec): ResolvedDataset {
  val hasValues = spec.values != null
  val hasPath = spec.path != null
  val hasUrl = spec.url != null
  val sourceCount = listOf(hasValues, hasPath, hasUrl).count { it }
  if (sourceCount == 0) return ResolvedDataset(spec.schema, emptyList())
  return resolveDatasetRecords(spec)
}

internal fun createDataset(spec: DatasetYamlSpec, storePath: Path): DatasetMetadata {
  val resolved = resolveDataset(spec)
  return createDataset(spec, resolved.schema, resolved.records, storePath)
}

internal fun createDataset(spec: DatasetYamlSpec, records: List<Map<String, Any>>, storePath: Path): DatasetMetadata {
  return createDataset(spec, spec.schema, records, storePath)
}

internal fun createDataset(spec: DatasetYamlSpec, schema: Map<String, String>, records: List<Map<String, Any>>, storePath: Path): DatasetMetadata {
  require(spec.name.isNotBlank()) { "Dataset name must not be blank" }
  require(schema.isNotEmpty()) { "Dataset must have at least one field" }
  schema.keys.forEach { fieldName ->
    require(FIELD_NAME_PATTERN.matches(fieldName)) {
      "Field name must be a valid identifier matching ${FIELD_NAME_PATTERN.pattern}, got '$fieldName'"
    }
  }
  spec.retention.maxSizeBytes?.let { require(it > 0) { "maxSizeBytes must be positive, got $it" } }
  spec.retention.maxAgeHours?.let { require(it > 0) { "maxAgeHours must be positive, got $it" } }
  spec.retention.maxWriteRpm?.let { require(it > 0) { "maxWriteRpm must be positive, got $it" } }

  val canonicalFields = schema.mapValues { (_, type) -> canonicalTypeName(type) }
  val retention = RetentionPolicy(
    maxSizeBytes = spec.retention.maxSizeBytes,
    maxAge = spec.retention.maxAgeHours?.hours,
    maxWriteRpm = spec.retention.maxWriteRpm,
  )
  val datasetId = DatasetIdentity.of(name = spec.name, fields = canonicalFields)
  val metadata = DatasetMetadata(
    id = datasetId,
    retention = retention,
    fields = canonicalFields,
  )

  if (records.isEmpty()) {
    val versionDir = storePath.resolve(spec.name).resolve(datasetId.version).also { it.createDirectories() }
    metadata.save(versionDir.resolve(".meta"))
  } else {
    val ctx = ChronicleQueueDatasetStorageContext(datastoreDir = storePath)
    ChronicleQueueDatasetStorage(ctx).use { storage ->
      storage.openToWrite(metadata).use { writer ->
        runBlocking {
          records.forEach { row -> writer.write(DatasetRecord(row)) }
        }
      }
    }
  }
  return metadata
}

/**
 * Creates a datastore from a list of dataset YAML specs in the given directory.
 * Returns the store path. Used by both `ifed data new` and `ifed agent` (yaml mode).
 */
internal fun createDatastoreFromSpecs(specs: List<DatasetYamlSpec>, storePath: Path): Path {
  specs.forEach { spec ->
    val resolved = resolveDataset(spec)
    createDataset(spec, resolved.schema, resolved.records, storePath)
  }
  return storePath
}
