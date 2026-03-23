package org.jetbrains.ifed.tool

import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import kotlinx.cli.ArgType
import kotlinx.cli.ExperimentalCli
import kotlinx.cli.Subcommand
import org.jetbrains.ifed.dataset.common.DatasetYamlSpec
import java.io.File

private const val DEFAULT_MAX_SIZE_BYTES = 100L * 1024 * 1024 // 100 MB
private const val DEFAULT_MAX_AGE_HOURS = 24L

@OptIn(ExperimentalCli::class)
class DataSpecCmd : Subcommand("spec", "Generate a dataset.yaml template") {
  private val datasetName by argument(
    ArgType.String,
    fullName = "name",
    description = "Dataset name",
  )

  private val yaml = ObjectMapper(YAMLFactory())
    .registerKotlinModule()
    .setSerializationInclusion(JsonInclude.Include.NON_NULL)

  override fun execute() {
    val file =
      File(datasetName).let { if (it.extension == "yaml" || it.extension == "yml") it else File("$datasetName.yaml") }
    val name = file.nameWithoutExtension
    val spec = DatasetYamlSpec(
      name = name,
      schema = mapOf("id" to "int32", "value" to "float32"),
      retention = DatasetYamlSpec.RetentionSpec(
        maxSizeBytes = DEFAULT_MAX_SIZE_BYTES,
        maxAgeHours = DEFAULT_MAX_AGE_HOURS,
      ),
      values = listOf(
        mapOf("id" to 1, "value" to 0.5),
        mapOf("id" to 2, "value" to 1.0),
      ),
    )
    require(!file.exists()) { "File already exists: ${file.absolutePath}. Delete it first or use a different directory." }
    file.parentFile?.mkdirs()
    yaml.writeValue(file, spec)
    println("Created ${file.absolutePath}")
  }
}
