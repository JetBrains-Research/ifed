package org.jetbrains.ifed.tool

import org.jetbrains.ifed.assigner.api.http.FleetFilter
import org.jetbrains.ifed.assigner.api.http.FleetSnapshot

fun renderFleet(filter: FleetFilter, snap: FleetSnapshot): List<String> {
  val summary = filterSummary(filter)
  val header = buildString {
    append("Available agents · ").append(snap.totalAvailable)
    append(" · replicas ").append(snap.replicasReached).append("/").append(snap.replicasTotal)
    if (summary.isNotEmpty()) append(" · ").append(summary)
  }

  val lines = mutableListOf(header)
  appendSection(lines, "POPULATION", snap.byPopulation)
  appendSection(lines, "VERSION", snap.byVersion)
  appendSection(lines, "ENGINE", snap.byEngine)
  appendSection(lines, "GPU", snap.byGpu)
  appendSection(lines, "OS", snap.byOs)
  return lines
}

private fun filterSummary(filter: FleetFilter): String {
  val parts = buildList {
    filter.population?.let { add("population=$it") }
    filter.version?.let { add("version=$it") }
    filter.engine?.let { add("engine=${it.name.lowercase()}") }
    filter.gpu?.let { add("gpu=$it") }
    filter.os?.let { add("os=$it") }
    filter.arch?.let { add("arch=$it") }
  }
  return parts.joinToString(" ")
}

private fun appendSection(lines: MutableList<String>, title: String, counts: Map<String, Int>) {
  if (counts.isEmpty()) return
  lines.add("")
  lines.add(title)
  val keyWidth = maxOf(counts.keys.maxOf { it.length }, title.length)
  for ((key, count) in counts.entries.sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })) {
    lines.add("  %-${keyWidth}s  %d".format(key, count))
  }
}
