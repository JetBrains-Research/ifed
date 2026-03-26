package org.jetbrains.ifed.engine.pytorch.common

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import java.nio.file.Path
import kotlin.io.path.readText

@JsonIgnoreProperties(ignoreUnknown = true)
data class FederateConfigJson(
  @JsonProperty("model_class") val modelClass: String = "",
  val optimizer: OptimizerJson? = null,
  val loss: String? = null,
  @JsonProperty("local_epochs") val localEpochs: Int = 1,
  @JsonProperty("batch_size") val batchSize: Int = 32,
  val datasets: Map<String, DatasetJson> = emptyMap(),
  val builders: Map<String, BuilderJson>? = null,
) {
  companion object {
    private val objectMapper = ObjectMapper().registerKotlinModule()

    fun parse(jsonText: String): FederateConfigJson =
      objectMapper.readValue(jsonText, FederateConfigJson::class.java)

    fun parse(path: Path): FederateConfigJson = parse(path.readText())
  }

  fun toJsonString(): String = objectMapper.writeValueAsString(this)

  fun toPlanConfig(): PlanConfig {
    val parsedBuilders = mutableMapOf<String, BuilderDescriptor>()
    val parsedDatasets = datasets.mapValues { (dsName, ds) ->
      val fields = mutableMapOf<String, FieldDescriptor>()
      for (field in ds.input) {
        fields[field.name] = field.toFieldDescriptor()
      }
      ds.target?.let { fields[it.name] = it.toFieldDescriptor() }

      val builder = builders?.get(dsName)
      if (builder != null && (builder.kind == "transformer" || builder.kind == "generator")) {
        val baseSchema = builder.baseSchema?.associate { it.name to it.toFieldDescriptor() } ?: emptyMap()
        parsedBuilders[dsName] = BuilderDescriptor(dsName, builder.baseDataset, fields.toMap(), baseSchema)
      }
      fields.toMap()
    }
    return PlanConfig(modelClass, parsedDatasets, parsedBuilders)
  }
}

@JsonIgnoreProperties(ignoreUnknown = true)
data class OptimizerJson(
  val type: String = "",
  val lr: Double = 0.01,
  val params: Map<String, Double>? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class DatasetJson(
  val input: List<FieldJson> = emptyList(),
  val target: FieldJson? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class FieldJson(
  val name: String = "",
  val dtype: String = "float32",
  val dims: List<Int>? = null,
) {
  fun toFieldDescriptor(): FieldDescriptor {
    val dataType = when (dtype.uppercase()) {
      "FLOAT32" -> DataType.FLOAT32
      "FLOAT64" -> DataType.FLOAT64
      "INT32" -> DataType.INT32
      "INT64" -> DataType.INT64
      else -> error("Unsupported dtype: $dtype")
    }
    val totalElements = if (dims.isNullOrEmpty()) 1 else dims.reduce { a, b -> a * b }
    return FieldDescriptor(dataType, totalElements)
  }
}

@JsonIgnoreProperties(ignoreUnknown = true)
data class BuilderJson(
  val kind: String = "",
  @JsonProperty("base_dataset") val baseDataset: String? = null,
  @JsonProperty("base_schema") val baseSchema: List<FieldJson>? = null,
)
