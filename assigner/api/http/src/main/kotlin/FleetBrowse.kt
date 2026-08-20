package org.jetbrains.ifed.assigner.api.http

import org.jetbrains.ifed.common.std.NoArg
import org.jetbrains.ifed.engine.api.common.ExecutionEngineType

@NoArg
data class FleetFilter(
  val population: String? = null,   // hierarchical; expanded like the poller
  val version: String? = null,      // VersionRange spec: "1.4.*", "1.2.3..", "1.2.3..1.5.0"
  val engine: ExecutionEngineType? = null,
  val engineVersion: List<String>? = null, // pytorch agent-abi VersionRange specs; any may match
  val runtimeVersion: String? = null,      // VersionRange spec for agent runtime version
  val gpu: Boolean? = null,
  val os: String? = null,
  val arch: String? = null,
  // Selectors "Name" or "Name:version", ANDed: an agent must hold every one of them. Also scopes
  // `schemas` to the selected datasets, so describing and filtering are one concept.
  val datasets: List<String>? = null,
  // Describe every dataset the matched agents hold. Opt-in, not the default: schemas are far
  // larger than the counts, and no caller that only wants the breakdown should pay for them.
  val describeAll: Boolean = false,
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

const val MAX_DATASET_SELECTOR_LEN = 256

// Both selector-shaped browse params go through this, so a malformed one is a 400 rather than a
// silently empty result.
fun validateDatasetSelector(selector: String) {
  require(selector.length <= MAX_DATASET_SELECTOR_LEN) {
    "dataset selector must be at most $MAX_DATASET_SELECTOR_LEN chars, got ${selector.length}"
  }
  val (name, version) = splitDatasetKey(selector)
  require(name.isNotBlank()) { "dataset selector must name a dataset, got '$selector'" }
  require(version == null || version.isNotBlank()) {
    "dataset selector version must not be empty after '$DATASET_KEY_SEPARATOR', got '$selector'"
  }
}

@NoArg
data class FleetSnapshot(
  val totalAvailable: Int,
  val replicasReached: Int,
  val replicasTotal: Int,
  val byPopulation: Map<String, Int>,
  val byVersion: Map<String, Int>,
  val byEngine: Map<String, Int>,   // NOT mutually exclusive: dual-engine counts in both; pytorch keyed "pytorch:<abi>"
  val byRuntimeVersion: Map<String, Int>,
  val byGpu: Map<String, Int>,      // keys "yes" / "no"
  val byOs: Map<String, Int>,
  val byDataset: Map<String, Int>,  // key "name:version", always present
  val schemas: Map<String, Map<String, String>>, // key "name:version" -> field -> type; only for filter.datasets
  // keys "name:version" whose holders reported no schema; never present in `schemas`
  val truncatedDatasets: Set<String> = emptySet(),
)

interface AssignerFleetApi {
  suspend fun browse(filter: FleetFilter, local: Boolean = false): FleetSnapshot
}
