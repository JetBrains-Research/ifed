package org.jetbrains.ifed.tool

import org.jetbrains.ifed.assigner.api.http.TaskErrorStats

/**
 * Writes a plain-text error summary for a finished or running task using [out] for every line.
 *
 * Shared between `TaskRunningScreen.printPlainErrorSummary` (non-TUI running screen) and
 * `TaskStatusCmd.printErrorSummary` (`ifed task status` CLI). Callers pass their own
 * [topN] (how many top messages to print) and [messageMax] (per-message truncation
 * width) so each caller keeps its historical limits.
 *
 * Output format (one line per row):
 * ```
 * Errors: total=<N> agents=<M>
 *   <PHASE>  <count>
 *   [<PHASE>] <truncated message>  (x<count>)
 * ```
 */
fun renderPlainErrorSummary(
  errors: TaskErrorStats,
  topN: Int,
  messageMax: Int,
  out: (String) -> Unit,
) {
  if (errors.totalReports == 0) return
  out("Errors: total=${errors.totalReports} agents=${errors.totalFailedAgents}")
  errors.countsByPhase.forEach { (phase, count) ->
    out("  ${phase.name.padEnd(9)} $count")
  }
  errors.topMessages.take(topN).forEach { mc ->
    val msg = if (mc.message.length <= messageMax) mc.message else mc.message.take(messageMax - 3) + "..."
    out("  [${mc.phase.name}] $msg  (x${mc.count})")
  }
}
