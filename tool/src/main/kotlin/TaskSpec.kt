package org.jetbrains.ifed.tool

import com.fasterxml.jackson.annotation.JsonProperty
import org.jetbrains.ifed.common.types.Requirements
import org.jetbrains.ifed.dataset.common.DatasetSpec
import java.nio.file.Path

data class TaskSpec(
  val population: String = "/",
  val cardinality: Int = 2,
  val version: String? = null,
  val iterations: Int = 2,
  val init: Path? = null,
  val datasets: List<TaskDatasetSpec>? = null,
  val assignSeparation: AssignSeparation? = null,
  val require: Requirements? = null,
  val gcs: String? = null,

  // PyTorch training config (root-level)
  val optimizer: OptimizerSpec? = null,
  val loss: String? = null,
  val input: Any? = null,
  val target: String? = null,

  @JsonProperty("local_epochs")
  val localEpochs: Int? = null,

  @JsonProperty("batch_size")
  val batchSize: Int? = null,
) {
  val inputFields: List<String>?
    get() = when (input) {
      null -> null
      is List<*> -> (input as List<*>).map { it.toString().trim() }
      is String -> (input as String).split(",").map { it.trim() }
      else -> listOf(input.toString().trim())
    }

  data class OptimizerSpec(
    @JsonProperty("weight_decay")
    val weightDecay: Double = 0.0,

    val type: String = "SGD",
    val lr: Double = 0.01,
    val momentum: Double = 0.0,
    val beta1: Double = 0.9,
    val beta2: Double = 0.999,
  )

  data class AssignSeparation(
    val iterationDelta: Long = 0
  )
}

data class TaskDatasetSpec(
  override val name: String = "",
  override val schema: Map<String, String> = emptyMap(),
  val minCount: Int = 1,
  val version: String? = null,
  val alias: String? = null,
  val builder: String? = null,
  val base: BaseSpec? = null,
) : DatasetSpec

data class BaseSpec(
  val name: String = "",
  val version: String? = null,
  val schema: Map<String, String>? = null,
)
