package org.jetbrains.ifed.common.types

import org.jetbrains.ifed.common.std.NoArg

@NoArg
data class DataAvailabilityPolicy(
  val dataset: String,
  val version: String?,
  val minCount: Int,
  val fields: Map<String, String>,
  val slice: Int?,
)

@NoArg
data class AssignSeparationPolicy(
  val iterationDelta: Long,
  val separationGroupKey: String?,
  val separationBaseIndex: Long,
)

@NoArg
data class ComputationPolicy(
  val dataAvailability: List<DataAvailabilityPolicy>,
  val assignSeparation: AssignSeparationPolicy,
  val require: Requirements,
)

@NoArg
data class MetricsSpec(
  val backend: String,
  val project: String,
)
