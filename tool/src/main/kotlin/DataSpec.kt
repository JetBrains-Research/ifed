package org.jetbrains.ifed.tool

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import kotlinx.cli.ArgType
import kotlinx.cli.ExperimentalCli
import kotlinx.cli.Subcommand
import java.io.File

private const val DEFAULT_MAX_SIZE_BYTES = 100L * 1024 * 1024 // 100 MB
private const val DEFAULT_MAX_AGE_HOURS = 24L

@OptIn(ExperimentalCli::class)
class DataSpec : Subcommand("spec", "Generate a dataset.yaml template") {
  private val datasetName by argument(
    ArgType.String,
    fullName = "name",
    description = "Dataset name",
  )

  private val yaml = ObjectMapper(YAMLFactory()).registerKotlinModule()

  override fun execute() {
    val spec = DatasetYamlSpec(
      name = datasetName,
      fields = mapOf("id" to "Int", "value" to "Float"),
      retention = DatasetYamlSpec.RetentionSpec(
        maxSizeBytes = DEFAULT_MAX_SIZE_BYTES,
        maxAgeHours = DEFAULT_MAX_AGE_HOURS,
      ),
    )
    val file = File("dataset.yaml")
    require(!file.exists()) { "File already exists: ${file.absolutePath}. Delete it first or use a different directory." }
    yaml.writeValue(file, spec)
    println("Created ${file.absolutePath}")
  }
}
