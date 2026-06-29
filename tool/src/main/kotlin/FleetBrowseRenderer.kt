package org.jetbrains.ifed.tool

import org.jetbrains.ifed.assigner.api.http.FleetFilter
import org.jetbrains.ifed.assigner.api.http.FleetSnapshot

private data class FleetRow(val dimension: String, val value: String, val count: Int)

fun renderFleet(
  filter: FleetFilter,
  snap: FleetSnapshot,
  bold: (String) -> String = { it },
): List<String> {
  val summary = filterSummary(filter)

  val sections = listOf(
    "population" to snap.byPopulation,
    "version" to snap.byVersion,
    "engine" to snap.byEngine,
    "runtime-version" to snap.byRuntimeVersion,
    "gpu" to snap.byGpu,
    "os" to snap.byOs,
  ).filter { it.second.isNotEmpty() }

  // Each group is a rule-separated block; the dimension is named only on its first row. Total goes last.
  val groups = mutableListOf<List<FleetRow>>()
  for ((title, counts) in sections) {
    val sorted = counts.entries.sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
    groups.add(sorted.mapIndexed { i, e -> FleetRow(if (i == 0) title else "", e.key, e.value) })
  }
  groups.add(listOf(FleetRow("total", "", snap.totalAvailable)))

  val rows = groups.flatten()
  val c1 = rows.maxOf { it.dimension.length }
  val c2 = maxOf("value".length, rows.maxOf { it.value.length })
  val c3 = maxOf("count".length, rows.maxOf { it.count.toString().length })

  fun rule(l: Char, m: Char, r: Char) =
    "$l${"─".repeat(c1 + 2)}$m${"─".repeat(c2 + 2)}$m${"─".repeat(c3 + 2)}$r"

  fun row(a: String, b: String, c: String): String {
    val dim = if (a.isEmpty()) "".padEnd(c1) else bold(a.padEnd(c1))
    return "│ $dim │ ${b.padEnd(c2)} │ ${c.padStart(c3)} │"
  }

  val lines = mutableListOf<String>()
  if (summary.isNotEmpty()) lines.add("filter: $summary")
  lines.add(rule('┌', '┬', '┐'))
  lines.add("│ ${"".padEnd(c1)} │ ${bold("value".padEnd(c2))} │ ${bold("count".padStart(c3))} │")
  for (group in groups) {
    lines.add(rule('├', '┼', '┤'))
    for (r in group) lines.add(row(r.dimension, r.value, r.count.toString()))
  }
  lines.add(rule('└', '┴', '┘'))
  if (snap.replicasReached < snap.replicasTotal) {
    lines.add("warning: reached only ${snap.replicasReached}/${snap.replicasTotal} replicas — counts may be undercounted")
  }
  return lines
}

private fun filterSummary(filter: FleetFilter): String {
  val parts = buildList {
    filter.population?.let { add("population=$it") }
    filter.version?.let { add("version=$it") }
    // Fold the bridge id into the engine echo: engine=pytorch:9f3a1c,pytorch:a2b4
    val eng = filter.engine
    val ev = filter.engineVersion
    when {
      eng != null && ev != null -> add("engine=" + ev.joinToString(",") { "${eng.name.lowercase()}:$it" })
      eng != null -> add("engine=${eng.name.lowercase()}")
      ev != null -> add("engine=" + ev.joinToString(",") { "pytorch:$it" })
    }
    filter.runtimeVersion?.let { add("runtime-version=$it") }
    filter.gpu?.let { add("gpu=$it") }
    filter.os?.let { add("os=$it") }
    filter.arch?.let { add("arch=$it") }
  }
  return parts.joinToString(" ")
}
