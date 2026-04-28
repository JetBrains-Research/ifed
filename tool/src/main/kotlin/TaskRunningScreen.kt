package org.jetbrains.ifed.tool

import com.github.ajalt.mordant.rendering.TextColors
import com.github.ajalt.mordant.rendering.TextStyles
import com.github.ajalt.mordant.terminal.Terminal
import com.github.ajalt.mordant.widgets.Panel
import org.jetbrains.ifed.assigner.api.http.ErrorCategory
import org.jetbrains.ifed.assigner.api.http.TaskErrorStats
import org.jetbrains.ifed.driver.api.http.FederatedTaskStatus
import org.jetbrains.ifed.driver.api.http.IterationPhase
import org.jetbrains.ifed.driver.api.http.displayLine
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Renders a running-task status screen for `ifed task wait`/`ifed task run`.
 *
 * Two modes:
 *   - Pretty (Mordant-framed panels, in-place refresh via ANSI cursor moves).
 *     Used when the terminal is interactive and the user did NOT pass `--plain`.
 *   - Plain (line-by-line prints). Used for non-TTY output or when `--plain`
 *     is set. Matches the historical CLI behaviour.
 *
 * The screen owns the user-visible state machine for an `ifed task run` invocation:
 * tool phases (compile, upload), task lifecycle (created, running iterations, done),
 * and any agent error rollups. Pre-task tool-phase info is rendered inside the same
 * panel as iteration progress, so the user sees a single growing frame instead of
 * line-by-line printlns above the panel.
 */
class TaskRunningScreen(
  private val plain: Boolean,
) : AutoCloseable {
  private val terminal: Terminal = Terminal()
  private val startedAtMs = System.currentTimeMillis()
  private val isPretty: Boolean = !plain && terminal.terminalInfo.interactive
  private val spinnerFrames = listOf("|", "/", "-", "\\")
  private var spinnerIndex = 0
  private var lastRenderedLines = 0

  // Mutable state — drives what the panel shows.
  // All access guarded by [lock] because the ticker thread also calls refresh().
  private val lock = Any()
  private var taskId: String? = null
  private var taskUrl: String? = null
  private var toolPhaseLabel: String? = null
  private var status: FederatedTaskStatus? = null
  private var done: Boolean = false

  // Periodic ticker that re-renders the panel every 200 ms so spinner and `elapsed=`
  // keep moving during slow phases (env.start, large uploads). Daemon thread, so it
  // never blocks JVM exit. Inactive in plain mode (no spinner there to animate).
  private val tickerExecutor: ScheduledExecutorService? = if (isPretty) {
    Executors.newSingleThreadScheduledExecutor { r ->
      Thread(r, "ifed-ui-ticker").apply { isDaemon = true }
    }
  } else null
  private val tickerHandle: ScheduledFuture<*>? = tickerExecutor?.scheduleAtFixedRate(
    { synchronized(lock) { if (!done) refresh(final = false) } },
    200L, 200L, TimeUnit.MILLISECONDS
  )

  // Pre-computed content width, so the panel doesn't jiggle as activity text changes.
  // Sized to fit the worst-case task line and submissions line — `Logs:` and `Result:`
  // are now printed outside the frame, so they don't influence the frame width.
  private val targetWidth: Int = listOf(
    "Task 00000000-0000-0000-0000-000000000000  elapsed=00h00m00s".length,
    "submissions: 999/999   ETA: 00h00m00s".length,
  ).max()

  companion object {
    private const val ESC = ""
  }

  private val ANSI_REGEX = Regex("\\[[0-9;]*[A-Za-z]")

  // Total slice of the bar reserved for tool phases (before iteration progress kicks in).
  // Iteration progress 0..100 maps onto the remaining (100 - TOOL_PHASE_BUDGET)%.
  private val TOOL_PHASE_BUDGET = 25

  // Per-phase base percentages, matched by label prefix so upload's dynamic suffix works.
  private val TOOL_PHASE_BASES: Map<String, Int> = linkedMapOf(
    "Compiling plan" to 0,
    "Starting environment" to 5,
    "Uploading artifacts" to 15,
  )

  /** Updates the current tool phase (e.g. "Compiling plan", "Uploading server_plan.pt"). */
  fun toolPhase(label: String) = synchronized(lock) {
    if (done) return@synchronized
    if (plain) {
      println("$label...")
      toolPhaseLabel = label
      return@synchronized
    }
    // On phase transition, leave a `✓ <previous>` marker above the frame so the user
    // sees confirmation of completed phases — fast phases (compile, upload) would
    // otherwise flash by before the next refresh overwrites them.
    val previous = toolPhaseLabel
    if (previous != null && previous != label) {
      clearPrevious()
      println("${TextColors.green("✓")} $previous")
    }
    toolPhaseLabel = label
    refresh(final = false)
  }

  /** Records the task ID (and optional task URL) once the driver has accepted the task. */
  fun taskCreated(taskId: String, taskUrl: String?) = synchronized(lock) {
    if (done) return@synchronized
    if (plain) {
      println("Task created: $taskId")
      taskUrl?.let { println("Task URL: $it") }
      this.taskId = taskId
      this.taskUrl = taskUrl
      this.toolPhaseLabel = null
      return@synchronized
    }
    val previous = toolPhaseLabel
    if (previous != null) {
      clearPrevious()
      println("${TextColors.green("✓")} $previous")
    }
    this.taskId = taskId
    this.taskUrl = taskUrl
    this.toolPhaseLabel = null
    refresh(final = false)
  }

  /** Records the local result path after the task finishes and result is downloaded. */
  fun setResultPath(path: String) {
    // Always println: in pretty mode the panel is already finalized at this point,
    // so the cursor is below it — this prints `Result:` outside the frame.
    println("Result: $path")
  }

  fun render(status: FederatedTaskStatus) = synchronized(lock) {
    if (done) return@synchronized
    this.status = status
    if (isPretty) {
      refresh(final = false)
    } else {
      renderPlain(status)
    }
  }

  /** Called after the task finishes. Emits a final summary including error stats. */
  fun finalize(status: FederatedTaskStatus) = synchronized(lock) {
    if (done) return@synchronized
    this.status = status
    done = true
    if (isPretty) {
      refresh(final = true)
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

  /**
   * Stops further panel updates and freezes the current frame in place.
   *
   * Called from the JVM shutdown hook so the live ticker doesn't keep redrawing
   * (with a now-misaligned cursor) after the terminal echoes the user's `^C`.
   * Idempotent and thread-safe.
   */
  fun cancelUpdates() = synchronized(lock) {
    done = true
    tickerHandle?.cancel(false)
  }

  override fun close() {
    tickerHandle?.cancel(false)
    tickerExecutor?.shutdown()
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

  private fun refresh(final: Boolean) {
    if (!isPretty) return
    clearPrevious()
    val body = buildBody(final)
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

  private fun buildBody(final: Boolean): String {
    val errors = status?.errors
    val hasErrors = errors != null && errors.totalReports > 0
    val elapsedSec = (System.currentTimeMillis() - startedAtMs) / 1000
    val elapsed = formatDuration(elapsedSec)
    val title = taskId ?: "<pending>"
    val titlePart = "Task $title"
    // Right-align elapsed at the panel's right border by padding between title and time.
    val gap = (targetWidth - titlePart.length - elapsed.length).coerceAtLeast(2)
    val header = TextStyles.bold(titlePart) + " ".repeat(gap) + TextColors.gray(elapsed)

    val rawLines = buildList {
      add(header)
      taskUrl?.let { add(TextColors.gray("URL: $it")) }
      addAll(buildActivityBlock(final).split('\n'))
      if (hasErrors) {
        addAll(buildCategoryLines(errors!!.countsByCategory).split('\n'))
      }
    }
    val padded = rawLines.joinToString("\n") { padToWidth(it) }
    return terminal.render(Panel(padded, expand = false))
  }

  private fun padToWidth(line: String): String {
    val visible = ANSI_REGEX.replace(line, "").length
    val pad = (targetWidth - visible).coerceAtLeast(0)
    return if (pad > 0) line + " ".repeat(pad) else line
  }

  private fun buildActivityBlock(final: Boolean): String {
    val progress = status?.progress
    val statusError = status?.error
    val spinner = when {
      final && statusError != null -> TextColors.red("[fail]")
      final -> TextColors.green("[ok]")
      else -> spinnerFrames[spinnerIndex]
    }
    val overallPct = computeOverallPercentage()

    return buildString {
      if (progress == null) {
        val label = toolPhaseLabel ?: if (taskId != null) "Waiting for first status update" else "Initializing"
        append(spinner).append("  ").append(label)
      } else {
        val phaseLabel = colorizePhase(progress.phase)
        append(spinner).append("  ")
        append("Iteration ")
        append(TextStyles.bold("${progress.currentIteration}/${progress.totalIterations}"))
        append("  ")
        append(phaseLabel)
        append("  ")
        append("$overallPct%")
      }
      append('\n')
      // Bar fills the full content width (panel-sized) and is shown from the start
      // — tool phases (compile/start-env/upload) advance it discretely before the
      // workflow's iteration progress takes over.
      append(renderProgressBar(overallPct, targetWidth))
      if (progress != null && progress.phase == IterationPhase.FEDERATE) {
        append('\n')
        append("submissions: ${progress.submissionsReceived}/${progress.submissionsExpected}")
      }
    }
  }

  /**
   * Maps the current state to a 0..100 overall-progress percentage.
   *
   * Tool phases consume the first 25%; iteration progress (workflow-reported) fills
   * the remaining 75%. Phase boundaries are matched by label prefix because upload
   * labels carry a dynamic suffix (`Uploading artifacts: server_plan.jar, ...`).
   */
  private fun computeOverallPercentage(): Int {
    val progress = status?.progress
    if (progress != null) {
      return TOOL_PHASE_BUDGET + (progress.percentage * (100 - TOOL_PHASE_BUDGET) / 100)
    }
    val label = toolPhaseLabel ?: return 0
    return TOOL_PHASE_BASES.entries.firstOrNull { label.startsWith(it.key) }?.value ?: 0
  }

  private fun buildCategoryLines(counts: Map<ErrorCategory, Int>): String {
    if (counts.isEmpty()) return ""
    return counts.entries
      .sortedWith(compareByDescending<Map.Entry<ErrorCategory, Int>> { it.value }.thenBy { it.key.name })
      .joinToString("\n") { (cat, count) -> TextColors.red("${cat.name}: $count") }
  }

  private fun renderProgressBar(percentage: Int, width: Int): String {
    // Render in half-cell resolution: each cell is either empty, left-half (╸), or full (━).
    // Pip/rich-style heavy horizontal — thin and smooth at 2x the cell count.
    val halves = (percentage.coerceIn(0, 100).toDouble() / 100 * width * 2).toInt()
    val full = halves / 2
    val hasHalf = halves % 2 == 1
    val empty = width - full - (if (hasHalf) 1 else 0)
    val filledPart = "━".repeat(full) + (if (hasHalf) "╸" else "")
    val emptyPart = "━".repeat(empty)
    return TextColors.green(filledPart) + TextColors.gray(emptyPart)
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

  private fun formatDuration(sec: Long): String {
    val h = sec / 3600
    val m = (sec % 3600) / 60
    val s = sec % 60
    return if (h > 0) "%dh%02dm%02ds".format(h, m, s)
    else if (m > 0) "%dm%02ds".format(m, s)
    else "%ds".format(s)
  }

  private fun printPlainErrorSummary(errors: TaskErrorStats) {
    renderPlainErrorSummary(errors) { println(it) }
  }
}
