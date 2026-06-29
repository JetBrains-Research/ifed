package org.jetbrains.ifed.assigner.api.http

import org.jetbrains.ifed.common.std.NoArg
import org.jetbrains.ifed.engine.api.common.ExecutionEngineType

@NoArg
data class FleetFilter(
  val population: String? = null,   // hierarchical; expanded like the poller
  val version: String? = null,      // VersionRange spec: "1.4.*", "1.2.3..", "1.2.3..1.5.0"
  val engine: ExecutionEngineType? = null,
  val engineVersion: List<String>? = null, // pytorch bridge id set membership
  val runtimeVersion: String? = null,      // VersionRange spec for agent runtime version
  val gpu: Boolean? = null,
  val os: String? = null,
  val arch: String? = null,
)

@NoArg
data class FleetSnapshot(
  val totalAvailable: Int,
  val replicasReached: Int,
  val replicasTotal: Int,
  val byPopulation: Map<String, Int>,
  val byVersion: Map<String, Int>,
  val byEngine: Map<String, Int>,   // NOT mutually exclusive: dual-engine counts in both; pytorch keyed "pytorch:<bridge>"
  val byRuntimeVersion: Map<String, Int>,
  val byGpu: Map<String, Int>,      // keys "gpu" / "cpu"
  val byOs: Map<String, Int>,
)

interface AssignerFleetApi {
  suspend fun browse(filter: FleetFilter, local: Boolean = false): FleetSnapshot
}
