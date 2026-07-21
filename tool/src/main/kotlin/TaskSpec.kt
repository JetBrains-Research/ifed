package org.jetbrains.ifed.tool

import com.fasterxml.jackson.annotation.JsonFormat
import java.nio.file.Path

data class TaskSpec(
  val population: String = "/",
  val cardinality: Int = 2,
  val version: String? = null,
  val iterations: Int = 2,
  val init: Path? = null,
  val datasets: List<TaskDatasetSpec>? = null,
  val assignSeparation: AssignSeparation? = null,

  // Agent requirements (formerly nested under `require:`)
  val cpuCount: Int? = null,
  val memoryMb: Int? = null,
  val diskAvailableMb: Long? = null,
  val gpu: Boolean? = null,
  val gpuMemoryMb: Long? = null,
  val sandboxHeapMb: Int? = null,

  @field:JsonFormat(with = [JsonFormat.Feature.ACCEPT_SINGLE_VALUE_AS_ARRAY])
  val os: List<String>? = null,

  @field:JsonFormat(with = [JsonFormat.Feature.ACCEPT_SINGLE_VALUE_AS_ARRAY])
  val arch: List<String>? = null,

  @field:JsonFormat(with = [JsonFormat.Feature.ACCEPT_SINGLE_VALUE_AS_ARRAY])
  val gpuName: List<String>? = null,

  @field:JsonFormat(with = [JsonFormat.Feature.ACCEPT_SINGLE_VALUE_AS_ARRAY])
  val engineVersion: List<String>? = null,

  val runtimeVersion: String? = null,

  val metrics: MetricsConfig? = null,
) {
  data class AssignSeparation(
    val iterationDelta: Long = 0,
    val separationGroupKey: String? = null,
    val separationBaseIndex: Long = 0,
  )
}

// task.yaml metrics block: backend is required (opting in means choosing one); project is optional
// and defaultedMetrics() resolves it to the task name.
data class MetricsConfig(
  val backend: String,
  val project: String? = null,
)

data class TaskDatasetSpec(
  val name: String = "",
  val minCount: Int = 1,
  val slice: Int? = null,
  val version: String? = null,
  val alias: String? = null,
)
