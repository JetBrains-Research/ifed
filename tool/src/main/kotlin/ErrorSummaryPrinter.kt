package org.jetbrains.ifed.tool

import org.jetbrains.ifed.assigner.api.http.ErrorCategory
import org.jetbrains.ifed.assigner.api.http.FailureCount
import org.jetbrains.ifed.assigner.api.http.TaskErrorStats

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
  diagnosticLines(errors.diagnostics.orEmpty()).forEach(out)
}

internal fun diagnosticLines(diagnostics: List<FailureCount>): List<String> = diagnostics.flatMap {
  listOf("  ${it.reason.name}: ${it.count} — ${it.reason.description}",
    "    Last confirmed stage: ${it.stage.description}. ${it.reason.hint}")
}
