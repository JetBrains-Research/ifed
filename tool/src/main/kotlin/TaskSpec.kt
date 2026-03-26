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
) {
  data class AssignSeparation(
    val iterationDelta: Long = 0
  )
}

data class TaskDatasetSpec(
  val name: String = "",
  val minCount: Int = 1,
  val version: String? = null,
  val alias: String? = null,
)
