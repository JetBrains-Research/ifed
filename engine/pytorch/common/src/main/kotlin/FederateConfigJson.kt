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
    // dtype -> DataType(+categorical) driven by the generated single-source table (ContractEnums).
    val handling = ContractEnums.DTYPES[dtype.lowercase()] ?: error("Unsupported dtype: $dtype")
    val totalElements = if (dims.isNullOrEmpty()) 1 else {
      var product = 1L // overflow-safe: a malicious shape must not wrap to a negative/zero element count
      for (d in dims) {
        if (d < 1) error("field '$name' has non-positive shape dimension: $d")
        product = Math.multiplyExact(product, d.toLong())
      }
      if (product > Int.MAX_VALUE) error("field '$name' shape product $product exceeds Int.MAX_VALUE")
      product.toInt()
    }
    return FieldDescriptor(handling.dataType, totalElements, handling.categorical)
  }
}
