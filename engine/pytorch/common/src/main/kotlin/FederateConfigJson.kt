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
) {
  fun availabilityFields(): Map<String, String> = fields.associate { field ->
    field.name to (field.dtype + field.dims.orEmpty().takeIf { it.isNotEmpty() }
      ?.joinToString(",", "[", "]").orEmpty())
  }
}

data class FieldJson(
  val name: String = "",
  @JsonProperty("type") val dtype: String = "float32",
  @JsonProperty("shape") val dims: List<Int>? = null,
) {
  fun toFieldDescriptor(): FieldDescriptor {
    val (dataType, categorical) = when (dtype.lowercase()) {
      "float16" -> DataType.FLOAT16 to false
      "bfloat16" -> DataType.BFLOAT16 to false
      "float32" -> DataType.FLOAT32 to false
      "float64" -> DataType.FLOAT64 to false
      "int8" -> DataType.INT8 to false
      "int16" -> DataType.INT16 to false
      "int32" -> DataType.INT32 to false
      "int64" -> DataType.INT64 to false
      "uint8" -> DataType.UINT8 to false
      "bool" -> DataType.BOOL to false
      "categorical" -> DataType.INT64 to true
      "string" -> DataType.STRING to false
      else -> error("Unsupported dtype: $dtype")
    }
    val totalElements = dims.orEmpty().fold(1L) { size, dimension ->
      if (dimension <= 0) throw DatasetSizeLimitException()
      val next = checkedSizeMultiply(size, dimension.toLong())
      if (next > MaterializationMemory.MAX_ARRAY_ELEMENTS) throw DatasetSizeLimitException()
      next
    }
    return FieldDescriptor(dataType, totalElements.toInt(), categorical, dims)
  }
}
