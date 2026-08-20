package org.jetbrains.ifed.assigner.core

import org.jetbrains.ifed.assigner.api.http.DatasetDescriptor
import org.jetbrains.ifed.assigner.api.http.FleetFilter
import org.jetbrains.ifed.assigner.api.http.FleetSnapshot
import org.jetbrains.ifed.assigner.api.http.MAX_DATASET_KEYS
import org.jetbrains.ifed.assigner.api.http.datasetKey
import org.jetbrains.ifed.assigner.api.http.splitDatasetKey
import org.jetbrains.ifed.assigner.api.http.validateDatasetSelector
import org.jetbrains.ifed.common.types.CapabilityMatcher
import org.jetbrains.ifed.common.types.Requirements
import org.jetbrains.ifed.population.VersionRange

object FleetAggregator {

  fun localSnapshot(agents: List<WaitingAgent>, filter: FleetFilter): FleetSnapshot {
    val normalizedPopulation = filter.population?.let {
      IterationSearch.validatePopulation(it)
      IterationSearch.normalizePopulation(it)
    }
    val versionRange = filter.version?.let { VersionRange.of(it) }
    val runtimeVersionRange = filter.runtimeVersion?.let { VersionRange.of(it) }
    val requirements = Requirements(
      gpu = filter.gpu,
      os = filter.os?.let { listOf(it) },
      arch = filter.arch?.let { listOf(it) },
      engineVersion = filter.engineVersion,
    )

    // Selector with no version pin matches any version of that dataset; multiple selectors AND.
    val selectors = filter.datasets.orEmpty()
      .onEach { validateDatasetSelector(it) }
      .map { splitDatasetKey(it) }

    val matched = agents.filter { agent ->
      val populationMatch = normalizedPopulation == null || normalizedPopulation in agent.populations
      val versionMatch = versionRange == null || versionRange.contains(agent.version)
      val runtimeVersionMatch = runtimeVersionRange == null || runtimeVersionRange.contains(agent.runtimeVersion)
      val capabilityMatch = CapabilityMatcher.matches(agent.capabilities, requirements, filter.engine)
      val datasetMatch = selectors.all { sel -> agent.datasets.any { it.matches(sel) } }
      populationMatch && versionMatch && runtimeVersionMatch && capabilityMatch && datasetMatch
    }

    val byPopulation = mutableMapOf<String, Int>()
    val byVersion = mutableMapOf<String, Int>()
    val byEngine = mutableMapOf<String, Int>()
    val byRuntimeVersion = mutableMapOf<String, Int>()
    val byGpu = mutableMapOf<String, Int>()
    val byOs = mutableMapOf<String, Int>()
    val byDataset = mutableMapOf<String, Int>()
    val truncated = mutableSetOf<String>()
    // Per-key tally of reported field maps; the schema is the one a majority of agents share (anti-poisoning).
    val schemaVotes = mutableMapOf<String, MutableMap<Map<String, String>, Int>>()

    for (agent in matched) {
      byPopulation.bump(agent.population)
      byVersion.bump(agent.version.toString())
      if (agent.capabilities.engine.kotlin == true) byEngine.bump("kotlin")
      // Always "pytorch:<abi>", so the row reads as the same thing the --engine filter takes.
      // An agent that declares no ABI shows as "pytorch:null" rather than merging into a
      // bucket that would otherwise be read as "any version".
      if (agent.capabilities.engine.pytorch == true) {
        byEngine.bump("pytorch:${agent.capabilities.engine.pytorchAbi}")
      }
      byRuntimeVersion.bump(agent.runtimeVersion.toString())
      byGpu.bump(if (agent.capabilities.hardware.gpu == true) "yes" else "no")
      byOs.bump(agent.capabilities.system.os ?: "unknown")
      for (descriptor in agent.datasets) {
        val key = datasetKey(descriptor.name, descriptor.version)
        byDataset.bump(key)
        // A truncated descriptor carries no fields, so it must not vote: an empty map could win the ballot.
        if (descriptor.truncated) {
          truncated += key
          continue
        }
        // Schemas are scoped to what was asked about: named selectors, or everything on request.
        if (filter.describeAll || selectors.any { descriptor.matches(it) }) {
          val votes = schemaVotes.getOrPut(key) { mutableMapOf() }
          votes[descriptor.fields] = (votes[descriptor.fields] ?: 0) + 1
        }
      }
    }

    val cappedByDataset = byDataset.capTopN { it.value }
    return FleetSnapshot(
      totalAvailable = matched.size,
      replicasReached = 1,
      replicasTotal = 1,
      byPopulation = byPopulation,
      byVersion = byVersion,
      byEngine = byEngine,
      byRuntimeVersion = byRuntimeVersion,
      byGpu = byGpu,
      byOs = byOs,
      byDataset = cappedByDataset,
      schemas = schemaVotes.mapValues { pickMajority(it.value) }.capTopN { byDataset[it.key] ?: 0 },
      truncatedDatasets = truncated.withinTable(cappedByDataset),
    )
  }

  fun merge(parts: List<FleetSnapshot>, replicasTotal: Int): FleetSnapshot {
    val mergedByDataset = parts.mergeCounts { it.byDataset }
    val cappedByDataset = mergedByDataset.capTopN { it.value }
    return FleetSnapshot(
      totalAvailable = parts.sumOf { it.totalAvailable },
      replicasReached = parts.size,
      replicasTotal = replicasTotal,
      byPopulation = parts.mergeCounts { it.byPopulation },
      byVersion = parts.mergeCounts { it.byVersion },
      byEngine = parts.mergeCounts { it.byEngine },
      byRuntimeVersion = parts.mergeCounts { it.byRuntimeVersion },
      byGpu = parts.mergeCounts { it.byGpu },
      byOs = parts.mergeCounts { it.byOs },
      byDataset = cappedByDataset,
      schemas = parts.mergeSchemas().capTopN { mergedByDataset[it.key] ?: 0 },
      truncatedDatasets = parts.flatMapTo(mutableSetOf()) { it.truncatedDatasets }.withinTable(cappedByDataset),
    )
  }

  private fun MutableMap<String, Int>.bump(key: String) {
    this[key] = (this[key] ?: 0) + 1
  }

  private fun List<FleetSnapshot>.mergeCounts(select: (FleetSnapshot) -> Map<String, Int>): Map<String, Int> {
    val merged = mutableMapOf<String, Int>()
    for (part in this) {
      for ((key, count) in select(part)) {
        merged[key] = (merged[key] ?: 0) + count
      }
    }
    return merged
  }

  // Per key, take the schema from the replica reporting the most agents for it — agent-weighted, so a
  // few rogue agents on a sparse replica can't outvote a replica that holds the honest majority.
  private fun List<FleetSnapshot>.mergeSchemas(): Map<String, Map<String, String>> {
    val result = mutableMapOf<String, Map<String, String>>()
    val best = mutableMapOf<String, Int>()
    for (part in this) {
      for ((key, fields) in part.schemas) {
        val count = part.byDataset[key] ?: 0
        if (count > (best[key] ?: -1)) {
          result[key] = fields
          best[key] = count
        }
      }
    }
    return result
  }

  // The field map the most agents reported for a key; ties broken deterministically by sorted-entry text.
  private fun pickMajority(votes: Map<Map<String, String>, Int>): Map<String, String> =
    votes.entries.sortedWith(
      compareByDescending<Map.Entry<Map<String, String>, Int>> { it.value }
        .thenBy { it.key.entries.sortedBy { e -> e.key }.joinToString(",") { e -> "${e.key}=${e.value}" } }
    ).first().key

  // A truncated key only means something next to its row, so it follows the capped key set.
  private fun Set<String>.withinTable(table: Map<String, Int>): Set<String> =
    filterTo(mutableSetOf()) { it in table }

  // Keep the top-N keys by descending weight then key — bounds the map under a descriptor flood.
  private fun <V> Map<String, V>.capTopN(weight: (Map.Entry<String, V>) -> Int): Map<String, V> =
    if (size <= MAX_DATASET_KEYS) this
    else entries.sortedWith(compareByDescending(weight).thenBy { it.key })
      .take(MAX_DATASET_KEYS).associate { it.key to it.value }

  // An unpinned selector (version == null) matches every version of that dataset.
  private fun DatasetDescriptor.matches(selector: Pair<String, String?>): Boolean =
    name == selector.first && (selector.second == null || version == selector.second)
}
