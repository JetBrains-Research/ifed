package org.jetbrains.ifed.assigner.api.http

import org.jetbrains.ifed.common.std.NoArg
import org.jetbrains.ifed.engine.api.common.*

@NoArg
data class WarningCount(val warning: ExecutionWarning, val count: Int)

fun mergeWarningCounts(reports: List<WarningCount>): List<WarningCount> {
  val groups = linkedMapOf<ExecutionWarning, Long>()
  val overflow = ExecutionWarning(WarningReason.DIAGNOSTICS_TRUNCATED, ExecutionStage.UNKNOWN, null)
  var omitted = 0L
  for (report in reports) {
    if (!report.warning.valid() || report.count <= 0) continue
    if (report.warning.reason == WarningReason.DIAGNOSTICS_TRUNCATED ||
        (report.warning !in groups && groups.size >= ExecutionWarning.MAX_WARNINGS - 1)) {
      omitted = (omitted + report.count).coerceAtMost(Int.MAX_VALUE.toLong())
    } else {
      groups[report.warning] = ((groups[report.warning] ?: 0) + report.count).coerceAtMost(Int.MAX_VALUE.toLong())
    }
  }
  return groups.entries.sortedBy { it.key.key() }.map { WarningCount(it.key, it.value.toInt()) } +
    if (omitted > 0) listOf(WarningCount(overflow, omitted.toInt())) else emptyList()
}
