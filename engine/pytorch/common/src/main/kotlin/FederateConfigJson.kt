package org.jetbrains.ifed.engine.pytorch.common

import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonProperty
import org.jetbrains.ifed.common.serialize.jsonMapper
import java.nio.file.Path
import kotlin.io.path.readText

/**
 * The slice of the plan's config.json that Kotlin consumes: the model class
 * name (logging) and dataset schemas (materialization). The full contract —
 * flow, optimizer, evaluation — is validated by the Python SDK and forwarded
 * to the C++ bridge as raw bytes; Kotlin neither models nor re-validates it.
 */
data class FederateConfigJson(
  @JsonProperty("model_class") val modelClass: String = "",
  val datasets: Map<String, DatasetJson> = emptyMap(),
) {
  companion object {
    private val objectMapper = jsonMapper()

    fun parse(jsonText: String): FederateConfigJson =
      objectMapper.readValue(jsonText, FederateConfigJson::class.java)

    fun parse(path: Path): FederateConfigJson = parse(path.readText())
  }

  fun toJsonString(): String = objectMapper.writeValueAsString(this)

  fun datasetSchemas(): Map<String, Map<String, FieldDescriptor>> =
    datasets.mapValues { (_, ds) -> ds.fields.associate { it.name to it.toFieldDescriptor() } }
}

@JsonInclude(JsonInclude.Include.NON_EMPTY)
data class DatasetJson(
  val fields: List<FieldJson> = emptyList(),
)

data class FieldJson(
  val name: String = "",
  @JsonProperty("type") val dtype: String = "float32",
  @JsonProperty("shape") val dims: List<Int>? = null,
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
