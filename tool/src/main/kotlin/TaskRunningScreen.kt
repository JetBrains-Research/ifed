package org.jetbrains.ifed.tool

import com.github.ajalt.mordant.rendering.TextColors
import com.github.ajalt.mordant.rendering.TextStyles
import com.github.ajalt.mordant.table.table
import com.github.ajalt.mordant.terminal.Terminal
import com.github.ajalt.mordant.widgets.Panel
import org.jetbrains.ifed.assigner.api.http.ErrorPhase
import org.jetbrains.ifed.assigner.api.http.MessageCount
import org.jetbrains.ifed.assigner.api.http.TaskErrorStats
import org.jetbrains.ifed.driver.api.http.FederatedTaskStatus
import org.jetbrains.ifed.driver.api.http.IterationPhase
import org.jetbrains.ifed.driver.api.http.TaskProgress
import org.jetbrains.ifed.driver.api.http.displayLine

/**
 * Renders a running-task status screen for `ifed task wait`/`ifed task run`.
 *
 * Two modes:
 *   - Pretty (Mordant-framed panels, in-place refresh via ANSI cursor moves).
 *     Used when the terminal is interactive and the user did NOT pass `--plain`.
 *   - Plain (single-line prints, carriage-return clearing). Used for non-TTY
 *     output or when `--plain` is set. Matches the historical CLI behaviour.
 */
class TaskRunningScreen(
  private val taskId: String,
  private val plain: Boolean,
) : AutoCloseable {
  private val terminal: Terminal = Terminal()
  private val startedAtMs = System.currentTimeMillis()
  private val isPretty: Boolean = !plain && terminal.terminalInfo.interactive
  private val spinnerFrames = listOf("|", "/", "-", "\\")
  private var spinnerIndex = 0
  private var lastRenderedLines = 0

  companion object {
    private const val ESC = ""
  }

  fun render(status: FederatedTaskStatus) {
    if (isPretty) {
      renderPretty(status, final = false)
    } else {
      renderPlain(status)
    }
  }

  /** Called after the task finishes. Emits a final summary including error stats. */
  fun finalize(status: FederatedTaskStatus) {
    if (isPretty) {
      clearPrevious()
      renderPretty(status, final = true)
    } else {
      val progress = status.progress
      if (progress != null) {
        print("\r$ESC[K${progress.displayLine()}")
      }
      println()
      val errors = status.errors
      if (errors != null && errors.totalReports > 0) {
        printPlainErrorSummary(errors)
      }
    }
  }

  override fun close() {
    // nothing to release; Mordant's Terminal is stateless
  }

  private fun renderPlain(status: FederatedTaskStatus) {
    val progress = status.progress
    val line = buildString {
      if (progress != null) append(progress.displayLine())
      val errors = status.errors
      if (errors != null && errors.totalReports > 0) {
        if (isNotEmpty()) append(" | ")
        append("errors=").append(errors.totalReports)
        append(" agents=").append(errors.totalFailedAgents)
      }
    }
    if (line.isNotEmpty()) {
      print("\r$ESC[K$line")
    }
  }

  private fun renderPretty(status: FederatedTaskStatus, final: Boolean) {
    clearPrevious()
    val body = buildBody(status, final)
    terminal.println(body)
    lastRenderedLines = body.count { it == '\n' } + 1
    if (!final) spinnerIndex = (spinnerIndex + 1) % spinnerFrames.size
  }

  private fun clearPrevious() {
    if (lastRenderedLines == 0) return
    // Move cursor up N lines, then clear from cursor down
    print("$ESC[${lastRenderedLines}A$ESC[0J")
    lastRenderedLines = 0
  }

  private fun buildBody(status: FederatedTaskStatus, final: Boolean): String {
    val sb = StringBuilder()
    sb.append(buildProgressBlock(status, final))
    val errors = status.errors
    if (errors != null && errors.totalReports > 0) {
      sb.append('\n')
      sb.append(buildErrorBlock(errors))
    }
    return sb.toString()
  }

  private fun buildProgressBlock(status: FederatedTaskStatus, final: Boolean): String {
    val progress = status.progress
    val elapsedSec = (System.currentTimeMillis() - startedAtMs) / 1000
    val elapsed = formatDuration(elapsedSec)
    val header = "${TextStyles.bold(TextColors.white("Task $taskId"))}  ${TextColors.gray("elapsed=$elapsed")}"

    val body = buildString {
      if (progress == null) {
        append("waiting for first status update...")
      } else {
        val spinner = if (final) TextColors.green("[ok]") else spinnerFrames[spinnerIndex]
        val phaseLabel = colorizePhase(progress.phase)
        append(spinner).append("  ")
        append("Iteration ")
        append(TextStyles.bold("${progress.currentIteration}/${progress.totalIterations}"))
        append("  ")
        append(phaseLabel)
        append('\n')
        append(renderProgressBar(progress.percentage))
        append("  ")
        append("${progress.percentage}%")
        if (progress.phase == IterationPhase.FEDERATE) {
          append('\n')
          append("submissions: ${progress.submissionsReceived}/${progress.submissionsExpected}")
          val eta = estimateEta(progress, elapsedSec)
          if (eta != null) {
            append("   ETA: ").append(TextColors.gray(eta))
          }
        }
      }
    }

    val content = "$header\n$body"
    return terminal.render(Panel(content, expand = false))
  }

  private fun buildErrorBlock(errors: TaskErrorStats): String {
    val head = TextStyles.bold(TextColors.red("Errors")) + "  " + TextColors.red(
      "total=${errors.totalReports}  agents=${errors.totalFailedAgents}"
    )
    val phaseBar = buildPhaseBarChart(errors.countsByPhase)
    val topMessagesTable = buildTopMessagesTable(errors.topMessages)
    val content = buildString {
      append(head)
      if (phaseBar.isNotEmpty()) {
        append('\n')
        append(phaseBar)
      }
      if (topMessagesTable != null) {
        append('\n')
        append(topMessagesTable)
      }
    }
    return terminal.render(Panel(content, expand = false))
  }

  private fun renderProgressBar(percentage: Int): String {
    val width = 40
    val filled = (percentage.coerceIn(0, 100).toDouble() / 100 * width).toInt()
    val empty = (width - filled).coerceAtLeast(0)
    return TextColors.green("#".repeat(filled)) + TextColors.gray("-".repeat(empty))
  }

  private fun buildPhaseBarChart(counts: Map<ErrorPhase, Int>): String {
    if (counts.isEmpty()) return ""
    val top = counts.entries.sortedByDescending { it.value }.take(5)
    val max = top.maxOfOrNull { it.value } ?: 0
    if (max == 0) return ""
    // Mordant 3.0.2 has no BarChart widget (only ProgressBar for animations); render
    // horizontal bars with Unicode full-blocks + a partial-block on the fractional tail
    // for 8x the resolution of plain "#" repetition. Kept inline because extracting a
    // separate widget would add more ceremony than the ~10 LOC it would save.
    val widthMax = 20
    val eighths = charArrayOf(' ', '▏', '▎', '▍', '▌', '▋', '▊', '▉')
    return top.joinToString("\n") { (phase, count) ->
      val scaled = count.toDouble() / max * widthMax
      val whole = scaled.toInt().coerceAtMost(widthMax)
      val fractionEighths = ((scaled - whole) * 8).toInt().coerceIn(0, 7)
      val bar = buildString {
        append("█".repeat(whole)) // full block U+2588
        if (whole < widthMax && fractionEighths > 0) append(eighths[fractionEighths])
      }.ifEmpty { "▏" } // always show at least a thin sliver if count > 0
      "${phase.name.padEnd(9)} $bar  $count"
    }
  }

  private fun buildTopMessagesTable(top: List<MessageCount>): String? {
    if (top.isEmpty()) return null
    val limited = top.take(5)
    return terminal.render(table {
      header { row("phase", "message", "count") }
      body {
        limited.forEach { mc ->
          row(mc.phase.name, truncate(mc.message, 60), mc.count)
        }
      }
    })
  }

  private fun colorizePhase(phase: IterationPhase): String {
    val label = phase.name
    return when (phase) {
      IterationPhase.INIT -> TextColors.gray(label)
      IterationPhase.PREPARE -> TextColors.yellow(label)
      IterationPhase.FEDERATE -> TextColors.cyan(label)
      IterationPhase.AGGREGATE -> TextColors.magenta(label)
      IterationPhase.FINALIZE -> TextColors.green(label)
    }
  }

  private fun estimateEta(progress: TaskProgress, elapsedSec: Long): String? {
    val pct = progress.percentage
    if (pct <= 0 || pct >= 100) return null
    val totalSec = (elapsedSec.toDouble() * 100 / pct).toLong()
    val remainSec = (totalSec - elapsedSec).coerceAtLeast(0)
    return formatDuration(remainSec)
  }

  private fun formatDuration(sec: Long): String {
    val h = sec / 3600
    val m = (sec % 3600) / 60
    val s = sec % 60
    return if (h > 0) "%dh%02dm%02ds".format(h, m, s)
    else if (m > 0) "%dm%02ds".format(m, s)
    else "%ds".format(s)
  }

  private fun truncate(s: String, max: Int): String {
    if (s.length <= max) return s
    return s.take(max - 1) + "..."
  }

  private fun printPlainErrorSummary(errors: TaskErrorStats) {
    renderPlainErrorSummary(errors, topN = 5, messageMax = 80) { println(it) }
  }
}
