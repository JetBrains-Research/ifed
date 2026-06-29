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
  val dataset: String? = null,      // describe selector "Name" or "Name:version"
)

// Single source of truth for joining a dataset name + version (matches the user-facing selector char).
const val DATASET_KEY_SEPARATOR = ':'

// Bounds memory under a descriptor flood: a snapshot keeps at most this many dataset keys (top-N by agent count).
const val MAX_DATASET_KEYS = 10_000

fun datasetKey(name: String, version: String): String = "$name$DATASET_KEY_SEPARATOR$version"

// Splits a "Name:version" key or a bare "Name" selector; version is null when absent.
fun splitDatasetKey(key: String): Pair<String, String?> =
  if (DATASET_KEY_SEPARATOR in key) key.substringBefore(DATASET_KEY_SEPARATOR) to key.substringAfter(DATASET_KEY_SEPARATOR)
  else key to null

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
  val byDataset: Map<String, Int>,  // key "name:version", always present
  val schemas: Map<String, Map<String, String>>, // key "name:version" -> field -> type; only when filter.dataset != null
)

interface AssignerFleetApi {
  suspend fun browse(filter: FleetFilter, local: Boolean = false): FleetSnapshot
}
