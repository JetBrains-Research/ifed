package org.jetbrains.ifed.tool

import java.nio.file.Path

data class TaskSpec(
  val population: String = "/",
  val cardinality: Int = 2,
  val version: String? = null,
  val iterations: Int = 2,
  val init: Path? = null,
  val dataAvailability: List<DataAvailability>? = null,
  val assignSeparation: AssignSeparation? = null,
  val gcs: String? = null,
) {
  data class DataAvailability(
    val dataset: String,
    val version: String? = null,
    val minCount: Int = 1,
  )

  data class AssignSeparation(
    val iterationDelta: Long = 0
  )
}
