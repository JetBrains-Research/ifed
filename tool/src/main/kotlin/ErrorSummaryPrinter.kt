package org.jetbrains.ifed.tool

import org.jetbrains.ifed.assigner.api.http.ErrorCategory
import org.jetbrains.ifed.assigner.api.http.TaskErrorStats
import org.jetbrains.ifed.driver.api.http.TaskMetrics
import java.util.Locale
import kotlin.math.abs

/**
 * Writes a plain-text error summary for a finished or running task using [out] for every line.
 *
 * Shared between `TaskRunningScreen.printPlainErrorSummary` (non-TUI running screen) and
 * `TaskStatusCmd.printErrorSummary` (`ifed task status` CLI). Prints every category with
 * a positive count, sorted by count desc and `category.name` asc as a stable tie-break.
 *
 * Output format (one line per row):
 * ```
 * Errors: total=<N> agents=<M>
 *   <PHASE>     <count>
 *   <CATEGORY>  <count>
 * ```
 */
fun renderPlainErrorSummary(
  errors: TaskErrorStats,
  out: (String) -> Unit,
) {
  if (errors.totalReports == 0) return
  out("Errors: total=${errors.totalReports} agents=${errors.totalFailedAgents}")
  errors.countsByPhase.forEach { (phase, count) ->
    out("  ${phase.name.padEnd(9)} $count")
  }
  errors.countsByCategory.entries
    .filter { it.value > 0 }
    .sortedWith(compareByDescending<Map.Entry<ErrorCategory, Int>> { it.value }.thenBy { it.key.name })
    .forEach { (cat, count) ->
      out("  ${cat.name.padEnd(20)} $count")
    }
}

// Latest-iteration metric lines as `name: value (±diff)` vs the previous iteration.
fun renderMetricsLines(metrics: TaskMetrics): List<String> {
  val sorted = metrics.perIteration.sortedBy { it.iteration }
  val latest = sorted.lastOrNull() ?: return emptyList()
  val previous = sorted.getOrNull(sorted.size - 2)?.metrics ?: emptyMap()
  return latest.metrics.entries.sortedBy { it.key }.map { (name, value) ->
    val prev = previous[name]
    if (prev == null) {
      "$name: ${formatMetric(value)}"
    } else {
      val diff = value - prev
      val sign = if (diff >= 0) "+" else "-"
      "$name: ${formatMetric(value)} ($sign${formatMetric(abs(diff))})"
    }
  }
}

private fun formatMetric(value: Double): String {
  if (value.isNaN() || value.isInfinite()) return value.toString()
  val formatted = String.format(Locale.US, "%.4g", value)
  if ('e' in formatted || 'E' in formatted) return formatted
  return if ('.' in formatted) formatted.trimEnd('0').trimEnd('.') else formatted
}
