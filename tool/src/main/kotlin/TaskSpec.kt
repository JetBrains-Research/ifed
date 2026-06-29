package org.jetbrains.ifed.tool

import com.fasterxml.jackson.annotation.JsonFormat
import com.fasterxml.jackson.annotation.JsonProperty
import java.nio.file.Path

data class TaskSpec(
  val population: String = "/",
  val cardinality: Int = 2,
  val version: String? = null,
  val iterations: Int = 2,
  val init: Path? = null,
  val datasets: List<TaskDatasetSpec>? = null,
  val assignSeparation: AssignSeparation? = null,
  val require: RequireSpec? = null,
  val gcs: String? = null,
) {
  data class AssignSeparation(
    val iterationDelta: Long = 0
  )
}

data class RequireSpec(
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

  @field:JsonProperty("engine-version")
  @field:JsonFormat(with = [JsonFormat.Feature.ACCEPT_SINGLE_VALUE_AS_ARRAY])
  val engineVersion: List<String>? = null,

  @field:JsonProperty("runtime-version")
  val runtimeVersion: String? = null,
)

data class TaskDatasetSpec(
  val name: String = "",
  val minCount: Int = 1,
  val slice: Int? = null,
  val version: String? = null,
  val alias: String? = null,
)
