package org.jetbrains.ifed.engine.pytorch.common

import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import java.nio.file.Path
import kotlin.io.path.readText

data class FederateConfigJson(
  @JsonProperty("model_class") val modelClass: String = "",
  val optimizer: OptimizerJson? = null,
  @JsonProperty("local_epochs") val localEpochs: Int = 1,
  @JsonProperty("batch_size") val batchSize: Int = 32,
  val datasets: Map<String, DatasetJson> = emptyMap(),
  val builders: Map<String, BuilderJson>? = null,
  @JsonProperty("forward_params") val forwardParams: List<String> = emptyList(),
  @JsonProperty("loss_params") val lossParams: List<String> = emptyList(),
  @JsonProperty("has_context") val hasContext: Boolean = false,
  /**
   * Dotted submodule prefixes — e.g. "ref_model." — whose parameters are
   * filtered from the output safetensors via startswith matching. Every
   * entry MUST be non-empty and end with '.'. An empty or un-terminated
   * entry would collapse into a match-everything rule and strip trainable
   * params from the output; parsing refuses such configs (CRIT-1 / CRIT-3).
   */
  @JsonProperty("exclude_param_prefixes") val excludeParamPrefixes: List<String> = emptyList(),
  /**
   * Exact parameter names that are frozen but cannot be coalesced into a
   * shared prefix. Matched by EQUALITY on the C++ side so a short frozen
   * leaf (e.g. "w") cannot shadow a longer trainable parameter ("weight").
   * Entries must be non-empty and contain no whitespace (CRIT-2).
   */
  @JsonProperty("exclude_param_exact") val excludeParamExact: List<String> = emptyList(),
  @JsonProperty("preprocess_params") val preprocessParams: List<String> = emptyList(),
  @JsonProperty("preprocess_cache") val preprocessCache: Boolean = false,
  /**
   * Hard cap on the cumulative byte size of preprocess() context tensors held
   * in CPU RAM during training. The C++ training loop and the eager
   * `federate()` both check the running total per chunk/field and abort with
   * a clear error before allocating beyond the cap, instead of risking an OOM.
   * Default: 4 GiB.
   */
  @JsonProperty("preprocess_context_size_limit_bytes")
  val preprocessContextSizeLimitBytes: Long = 4_000_000_000L,
) {
  init {
    // Guard against malicious or malformed configs. All downstream code
    // (C++ starts_with_any, the save filter) trusts these entries to be
    // well-formed; one empty string would silently drop every trainable
    // param from the aggregation payload.
    for (p in excludeParamPrefixes) {
      require(p.isNotEmpty() && p.isNotBlank()) {
        "exclude_param_prefixes entry must be non-empty and non-blank; got: '$p'"
      }
      require(p.endsWith('.')) {
        "exclude_param_prefixes entry must end with '.' (use exclude_param_exact for full names); got: '$p'"
      }
    }
    for (n in excludeParamExact) {
      require(n.isNotEmpty() && n.isNotBlank()) {
        "exclude_param_exact entry must be non-empty and non-blank; got: '$n'"
      }
      require(!n.any { it.isWhitespace() }) {
        "exclude_param_exact entry must not contain whitespace; got: '$n'"
      }
    }
  }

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
      excludeParamPrefixes = excludeParamPrefixes,
      excludeParamExact = excludeParamExact,
      preprocessParams = preprocessParams,
      preprocessCache = preprocessCache,
      preprocessContextSizeLimitBytes = preprocessContextSizeLimitBytes,
    )
  }
}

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
