package org.jetbrains.ifed.engine.pytorch.common

import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonProperty
import org.jetbrains.ifed.common.serialize.jsonMapper
import java.nio.file.Path
import kotlin.io.path.readText

data class FederateConfigJson(
  @JsonProperty("model_class") val modelClass: String = "",
  val flow: FlowJson = FlowJson(),
  @JsonProperty("batch_size") val batchSize: Int = 32,
  val datasets: Map<String, DatasetJson> = emptyMap(),
) {
  init {
    require(flow.kind in setOf("train", "evaluate", "collect")) {
      "flow.kind must be 'train', 'evaluate', or 'collect'; got: '${flow.kind}'"
    }
    if (flow.kind == "evaluate") {
      require(flow.optimizer == null) {
        "flow.kind='evaluate' must not carry an optimizer; got: ${flow.optimizer}"
      }
    }
    if (flow.evaluate != null) {
      require(flow.evaluate.stage in 1..7) {
        "flow.evaluate.stage must be a bitmask in 1..7; got: ${flow.evaluate.stage}"
      }
      require(flow.evaluate.datasetFrac > 0.0 && flow.evaluate.datasetFrac < 1.0) {
        "flow.evaluate.dataset_frac must be in (0, 1); got: ${flow.evaluate.datasetFrac}"
      }
    }
  }

  companion object {
    private val objectMapper = jsonMapper()

    fun parse(jsonText: String): FederateConfigJson =
      objectMapper.readValue(jsonText, FederateConfigJson::class.java)

    fun parse(path: Path): FederateConfigJson = parse(path.readText())
  }

  fun toJsonString(): String = objectMapper.writeValueAsString(this)

  fun toPlanConfig(): PlanConfig {
    val parsedDatasets = datasets.mapValues { (_, ds) ->
      ds.fields.associate { it.name to it.toFieldDescriptor() }
    }
    return PlanConfig(
      modelClass = modelClass,
      datasets = parsedDatasets,
    )
  }
}

data class FlowJson(
  val kind: String = "train",
  val optimizer: OptimizerJson? = null,
  @JsonProperty("local_epochs") val localEpochs: Int = 1,
  val shuffle: Boolean = true,
  val evaluate: EvaluateJson? = null,
)

data class EvaluateJson(
  val stage: Int = 0,
  @JsonProperty("dataset_frac") val datasetFrac: Double = 0.0,
)

data class OptimizerJson(
  val type: String = "",
  val lr: Double = 0.01,
  val params: Map<String, Double>? = null,
)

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

