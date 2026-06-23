package org.jetbrains.ifed.assigner.core

import org.jetbrains.ifed.assigner.api.http.FleetFilter
import org.jetbrains.ifed.assigner.api.http.FleetSnapshot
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
    val requirements = Requirements(
      gpu = filter.gpu,
      os = filter.os?.let { listOf(it) },
      arch = filter.arch?.let { listOf(it) },
    )

    val matched = agents.filter { agent ->
      val populationMatch = normalizedPopulation == null || normalizedPopulation in agent.populations
      val versionMatch = versionRange == null || versionRange.contains(agent.version)
      val capabilityMatch = CapabilityMatcher.matches(agent.capabilities, requirements, filter.engine)
      populationMatch && versionMatch && capabilityMatch
    }

    val byPopulation = mutableMapOf<String, Int>()
    val byVersion = mutableMapOf<String, Int>()
    val byEngine = mutableMapOf<String, Int>()
    val byGpu = mutableMapOf<String, Int>()
    val byOs = mutableMapOf<String, Int>()

    for (agent in matched) {
      byPopulation.bump(agent.population)
      byVersion.bump(agent.version.toString())
      if (agent.capabilities.engine.kotlin == true) byEngine.bump("kotlin")
      if (agent.capabilities.engine.pytorch == true) byEngine.bump("pytorch")
      byGpu.bump(if (agent.capabilities.hardware.gpu == true) "gpu" else "cpu")
      byOs.bump(agent.capabilities.system.os ?: "unknown")
    }

    return FleetSnapshot(
      totalAvailable = matched.size,
      replicasReached = 1,
      replicasTotal = 1,
      byPopulation = byPopulation,
      byVersion = byVersion,
      byEngine = byEngine,
      byGpu = byGpu,
      byOs = byOs,
    )
  }

  fun merge(parts: List<FleetSnapshot>, replicasTotal: Int): FleetSnapshot = FleetSnapshot(
    totalAvailable = parts.sumOf { it.totalAvailable },
    replicasReached = parts.size,
    replicasTotal = replicasTotal,
    byPopulation = parts.mergeCounts { it.byPopulation },
    byVersion = parts.mergeCounts { it.byVersion },
    byEngine = parts.mergeCounts { it.byEngine },
    byGpu = parts.mergeCounts { it.byGpu },
    byOs = parts.mergeCounts { it.byOs },
  )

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
}
