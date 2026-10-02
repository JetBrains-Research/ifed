package org.jetbrains.ifed.tool

import org.jetbrains.ifed.assigner.api.http.ErrorCategory
import org.jetbrains.ifed.assigner.api.http.FailureCount
import org.jetbrains.ifed.engine.api.common.FieldObservation
import org.jetbrains.ifed.engine.api.common.ExecutionStage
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

internal fun diagnosticLines(diagnostics: List<FailureCount>): List<String> = diagnostics.flatMap { group ->
  if (group.overflow == true) listOf("  Other diagnostic groups: ${group.count}")
  else if (group.stage in setOf(
      ExecutionStage.PLAN_DOWNLOAD, ExecutionStage.INPUT_STATE_DOWNLOAD, ExecutionStage.RESULT_UPLOAD)) {
    listOf("  ${group.stage.description} failed: ${group.count}",
      "    ${group.reason.description}" + if (group.retriesExhausted == true) " Retries exhausted." else "")
  }
  else buildList {
    add("  ${group.reason.name}: ${group.count} — ${group.reason.description}")
    add("    Last confirmed stage: ${group.stage.description}. ${group.reason.hint}")
    group.location?.let { add("    Location: ${it.file}:${it.line} — ${it.function}()") }
    if (!group.fields.isNullOrEmpty()) add("    Fields: ${group.fields.orEmpty().joinToString { it.label() }}")
    group.examples.orEmpty().forEach { example ->
      add("    Example (${example.count} reports): ${example.fields.joinToString("; ") { observationText(it) }}")
    }
    if (group.examples.orEmpty().isNotEmpty() && (group.otherCount ?: 0) > 0) {
      add("    Other variations: ${group.otherCount} reports")
    }
  }
}

private fun observationText(value: FieldObservation): String = buildString {
  append(value.field.label()).append(": ")
  value.expected?.let { append("expected ").append(it.display()).append(", ") }
  append(value.actual?.display() ?: "unavailable")
}
