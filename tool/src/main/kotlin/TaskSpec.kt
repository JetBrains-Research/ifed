package org.jetbrains.ifed.tool

import org.jetbrains.ifed.engine.api.ExecutionEngineType
import java.nio.file.Path

data class TaskSpec(
  val population: String,
  val dataset: String,
  val cardinality: Int = 2,
  val version: String? = null,
  val iterations: Int = 2,
  val engine: ExecutionEngineType = ExecutionEngineType.KOTLIN,
  val plan: Path? = null,
  val init: Path? = null,
  val datasets: List<Map<String, String>> = emptyList(),
  val dataAvailability: DataAvailability? = null,
  val assignSeparation: AssignSeparation? = null,
) {
  data class DataAvailability(
    val dataset: String,
    val minCount: Int? = 1
  )

  data class AssignSeparation(
    val iterationDelta: Int? = 0
  )
}
