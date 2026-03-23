package org.jetbrains.ifed.tool

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import kotlinx.cli.ArgType
import kotlinx.cli.ExperimentalCli
import kotlinx.cli.Subcommand
import kotlinx.coroutines.runBlocking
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

private val DATASET_NAME_PATTERN = Regex("^[a-zA-Z0-9][a-zA-Z0-9_-]{0,63}$")
private val FIELD_NAME_PATTERN = Regex("^[a-zA-Z_][a-zA-Z0-9_]{0,63}$")

@OptIn(ExperimentalCli::class)
class DataSetCmd : Subcommand("set", "Create a dataset from a YAML spec") {
  private val specPath by argument(
    ArgType.String,
    fullName = "spec",
    description = "Path to dataset.yaml",
  )

  private val store by argument(
    ArgType.String,
    fullName = "store",
    description = "Dataset store directory",
  )

  private val yaml = ObjectMapper(YAMLFactory()).registerKotlinModule()

  override fun execute() {
    val specFile = File(specPath)
    require(specFile.exists()) { "Spec file not found: $specPath" }
    val spec = yaml.readValue(specFile, DatasetYamlSpec::class.java)
    val metadata = createDataset(spec, Path.of(store))
    println("Dataset created:")
    println("  name:    ${metadata.id.name}")
    println("  version: ${metadata.id.version}")
    println("  fields:  ${metadata.fields.mapValues { (_, v) -> v.removePrefix("kotlin.") }}")
    println("  store:   ${Path.of(store).toAbsolutePath()}")
  }
}

internal fun createDataset(spec: DatasetYamlSpec, storePath: Path): DatasetMetadata {
  require(spec.name.isNotBlank()) { "Dataset name must not be blank" }
  require(DATASET_NAME_PATTERN.matches(spec.name)) {
    "Dataset name must match ${DATASET_NAME_PATTERN.pattern}, got '${spec.name}'"
  }
  require(spec.schema.isNotEmpty()) { "Dataset must have at least one field" }
  spec.schema.keys.forEach { fieldName ->
    require(FIELD_NAME_PATTERN.matches(fieldName)) {
      "Field name must be a valid identifier matching ${FIELD_NAME_PATTERN.pattern}, got '$fieldName'"
    }
  }
  spec.retention.maxSizeBytes?.let { require(it > 0) { "maxSizeBytes must be positive, got $it" } }
  spec.retention.maxAgeHours?.let { require(it > 0) { "maxAgeHours must be positive, got $it" } }
  spec.retention.maxWriteRpm?.let { require(it > 0) { "maxWriteRpm must be positive, got $it" } }

  val canonicalFields = spec.schema.mapValues { (_, type) -> canonicalTypeName(type) }
  val version = DatasetIdentity.computeVersion(canonicalFields)
  val retention = RetentionPolicy(
    maxSizeBytes = spec.retention.maxSizeBytes,
    maxAge = spec.retention.maxAgeHours?.hours,
    maxWriteRpm = spec.retention.maxWriteRpm,
  )
  val metadata = DatasetMetadata(
    id = DatasetIdentity(name = spec.name, version = version),
    retention = retention,
    fields = canonicalFields,
  )

  val rows = spec.values
  if (rows.isNullOrEmpty()) {
    val versionDir = storePath.resolve(spec.name).resolve(version).also { it.createDirectories() }
    metadata.save(versionDir.resolve(".meta"))
  } else {
    val ctx = ChronicleQueueDatasetStorageContext(datastoreDir = storePath)
    ChronicleQueueDatasetStorage(ctx).use { storage ->
      storage.openToWrite(metadata).use { writer ->
        runBlocking {
          rows.forEach { row -> writer.write(DatasetRecord(row)) }
        }
      }
    }
  }
  return metadata
}
