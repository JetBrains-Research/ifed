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
  val builders: Map<String, BuilderJson>? = null,
  @JsonProperty("forward_params") val forwardParams: List<String> = emptyList(),
  @JsonProperty("loss_params") val lossParams: List<String> = emptyList(),
  @JsonProperty("has_context") val hasContext: Boolean = false,
  @JsonProperty("preprocess_params") val preprocessParams: List<String> = emptyList(),
  @JsonProperty("preprocess_cache") val preprocessCache: Boolean = false,
  /** Default 4 GiB cap on accumulated preprocess() context; throws before silent OOM. */
  @JsonProperty("preprocess_context_size_limit_bytes")
  val preprocessContextSizeLimitBytes: Long = 4_000_000_000L,
) {
  init {
    require(flow.kind == "train" || flow.kind == "evaluate") {
      "flow.kind must be 'train' or 'evaluate'; got: '${flow.kind}'"
    }
    if (flow.kind == "evaluate") {
      require(flow.optimizer == null) {
        "flow.kind='evaluate' must not carry an optimizer; got: ${flow.optimizer}"
      }
    }
    // evaluate_present without eval flags is allowed (declared but not dispatched).
    if (flow.evaluateBefore || flow.evaluateAfter || flow.evaluateRunning) {
      require(flow.evaluatePresent) {
        "flow.evaluate_{before,after,running} requires evaluate_present=true (the model must define evaluate())"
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
    val parsedBuilders = mutableMapOf<String, BuilderDescriptor>()
    val parsedDatasets = datasets.mapValues { (dsName, ds) ->
      val fields = mutableMapOf<String, FieldDescriptor>()
      for (field in ds.fields) {
        fields[field.name] = field.toFieldDescriptor()
      }

      val builder = builders?.get(dsName)
      if (builder != null && (builder.kind == "transformer" || builder.kind == "generator")) {
        val baseSchema = builder.baseSchema?.associate { it.name to it.toFieldDescriptor() } ?: emptyMap()
        parsedBuilders[dsName] = BuilderDescriptor(builder.baseDataset, fields.toMap(), baseSchema)
      }
      fields.toMap()
    }
    return PlanConfig(
      modelClass = modelClass,
      datasets = parsedDatasets,
      builders = parsedBuilders,
      forwardParams = forwardParams,
      lossParams = lossParams,
      hasContext = hasContext,
      preprocessParams = preprocessParams,
      preprocessCache = preprocessCache,
      preprocessContextSizeLimitBytes = preprocessContextSizeLimitBytes,
    )
  }
}

/** Mirrors `Flow.Train` / `Flow.Evaluate` in ifed.py; discriminated by `kind`. */
data class FlowJson(
  val kind: String = "train",
  val optimizer: OptimizerJson? = null,
  @JsonProperty("local_epochs") val localEpochs: Int = 1,
  @JsonProperty("evaluate_before") val evaluateBefore: Boolean = false,
  @JsonProperty("evaluate_after") val evaluateAfter: Boolean = false,
  @JsonProperty("evaluate_running") val evaluateRunning: Boolean = false,
  @JsonProperty("evaluate_present") val evaluatePresent: Boolean = false,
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

data class BuilderJson(
  val kind: String = "",
  @JsonProperty("base_dataset") val baseDataset: String? = null,
  @JsonProperty("base_schema") val baseSchema: List<FieldJson>? = null,
)
