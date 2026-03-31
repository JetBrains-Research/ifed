package org.jetbrains.ifed.tool

import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import kotlinx.cli.ArgType
import kotlinx.cli.ExperimentalCli
import kotlinx.cli.Subcommand
import kotlinx.cli.default
import org.jetbrains.ifed.dataset.common.DatasetYamlSpec
import java.io.File

@OptIn(ExperimentalCli::class)
class DataNewCmd : Subcommand("new", "Generate dataset YAML template (Iris + SelfTest)") {
  private val outputName by option(
    ArgType.String,
    fullName = "name",
    shortName = "n",
    description = "Output filename (without extension). Default: datasets",
  ).default("datasets")

  private val yaml = ObjectMapper(YAMLFactory())
    .registerKotlinModule()
    .setDefaultPropertyInclusion(JsonInclude.Include.NON_NULL)

  override fun execute() {
    val file =
      File(outputName).let { if (it.extension == "yaml" || it.extension == "yml") it else File("$outputName.yaml") }

    val specs = listOf(
      DatasetYamlSpec(
        name = "Iris",
        schema = mapOf(
          "sepal_length" to "float32",
          "sepal_width" to "float32",
          "petal_length" to "float32",
          "petal_width" to "float32",
          "species" to "int64",
        ),
        url = "https://huggingface.co/datasets/hitorilabs/iris/resolve/main/data/train-00000-of-00001-e6f8777399c691a5.parquet",
      ),
      DatasetYamlSpec(
        name = "SelfTest",
        schema = mapOf("count" to "int32"),
        values = listOf(
          mapOf("count" to 1),
          mapOf("count" to 2),
          mapOf("count" to 3),
        ),
      ),
    )

    require(!file.exists()) { "File already exists: ${file.absolutePath}. Delete it first or use a different directory." }
    file.parentFile?.mkdirs()
    yaml.writeValue(file, specs)
    println("Created ${file.absolutePath}")
  }
}
