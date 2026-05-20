package org.jetbrains.ifed.tool

import com.github.ajalt.mordant.rendering.TextAlign
import com.github.ajalt.mordant.rendering.TextColors
import com.github.ajalt.mordant.rendering.TextStyles
import com.github.ajalt.mordant.terminal.Terminal
import com.github.ajalt.mordant.widgets.Panel
import org.jetbrains.ifed.assigner.api.http.ErrorCategory
import org.jetbrains.ifed.engine.sandbox.pool.TraceSink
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
  // Mordant's `terminalInfo.interactive` returns true in PyCharm/IntelliJ Run
  // tool windows because the IDE wires the process through pty4j (real PTY) —
  // but the run console's renderer drops cursor-move escapes Mordant uses to
  // redraw the panel in place, leaving fragmented box chars. Detect IDE-spawned
  // contexts and force plain mode there.
  private val isPretty: Boolean = !plain &&
    terminal.terminalInfo.interactive &&
    !isJetBrainsRunConsole() &&
    System.getenv("TERM") != "dumb"

  private fun isJetBrainsRunConsole(): Boolean {
    // macOS launchd sets __CFBundleIdentifier on every process to the bundle ID
    // of the parent app. JetBrains IDEs (PyCharm, IDEA, RubyMine, GoLand, …)
    // all share the `com.jetbrains.` prefix.
    val bundleId = System.getenv("__CFBundleIdentifier")
    if (bundleId != null && bundleId.startsWith("com.jetbrains.")) return true
    // Linux/Windows fallbacks — IDE-side env vars present in some launch configs.
    if (System.getenv("PYCHARM_HOSTED") != null) return true
    if (System.getenv("IDEA_INITIAL_DIRECTORY") != null) return true
    if (System.getenv("INTELLIJ_ENVIRONMENT_READER") != null) return true
    return false
  }
  // Knight Rider — a single bright cell sliding back and forth in a 4-cell track.
  // 6 frames covering →→→ then ←← (the endpoints aren't repeated).
  private val spinnerFrames = listOf(
    TextColors.cyan("▰") + TextColors.gray("▱▱▱"),
    TextColors.gray("▱") + TextColors.cyan("▰") + TextColors.gray("▱▱"),
    TextColors.gray("▱▱") + TextColors.cyan("▰") + TextColors.gray("▱"),
    TextColors.gray("▱▱▱") + TextColors.cyan("▰"),
    TextColors.gray("▱▱") + TextColors.cyan("▰") + TextColors.gray("▱"),
    TextColors.gray("▱") + TextColors.cyan("▰") + TextColors.gray("▱▱"),
  )
  private var spinnerIndex = 0
  private var lastRenderedLines = 0

  // Mutable state — drives what the panel shows.
  // All access guarded by [lock] because the ticker thread also calls refresh().
  private val lock = Any()
  private var taskId: String? = null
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
    { synchronized(lock) { if (!done && taskId != null) refresh(final = false) } },
    200L, 200L, TimeUnit.MILLISECONDS
  )

  init {
    // Route worker `println("#...")` trace lines through the screen so they land
    // above the live frame in yellow instead of corrupting cursor position via bare
    // System.out.println.
    TraceSink.setConsumer(::traceLine)
  }

  // Pre-computed content width, so the panel doesn't jiggle as activity text changes.
  // Sized to fit the worst-case combined activity line (spinner + iteration + phase +
  // submissions + percentage + elapsed) and to leave room for the task-id title that
  // now sits in the top border.
  private val targetWidth: Int = listOf(
    // "[fail]  Iteration 99/99  AGGREGATE  999/999  100%   00h00m00s"
    "[fail]  Iteration 99/99  AGGREGATE  999/999  100%   00h00m00s".length,
    // "Task <UUID>" title with a couple of cells of border padding.
    "Task 00000000-0000-0000-0000-000000000000  ".length,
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
    toolPhaseLabel = label
    clearPrevious()
    if (previous != null && previous != label) {
      println("${TextColors.green("✓")} $previous")
    }
    val body = buildBody(false)
    val rendered = terminal.render(body) + "\n"
    print(rendered)
    lastRenderedLines = rendered.count { it == '\n' }
    spinnerIndex = (spinnerIndex + 1) % spinnerFrames.size
  }

  /** Records the task ID (and optional task URL) once the driver has accepted the task. */
  fun taskCreated(taskId: String, taskUrl: String?) = synchronized(lock) {
    if (done) return@synchronized
    if (plain) {
      println("Task created: $taskId")
      taskUrl?.let { println("Status: $it") }
      this.taskId = taskId
      this.toolPhaseLabel = null
      return@synchronized
    }
    // Clear the frame, print any completed-phase marker and the (often very long)
    // task URL above the frame so the URL doesn't blow out the panel width, then
    // redraw the frame fresh.
    val previous = toolPhaseLabel
    if (previous != null || taskUrl != null) clearPrevious()
    if (previous != null) {
      println("${TextColors.green("✓")} $previous")
    }
    if (taskUrl != null) {
      println("Status: $taskUrl")
    }
    this.taskId = taskId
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

  /**
   * Renders one trace line above the live frame in yellow. Mirrors the `✓ <phase>`
   * marker pattern: erase the current frame, print the static line, redraw the
   * frame below. Called from any thread via [TraceSink].
   */
  private fun traceLine(line: String) = synchronized(lock) {
    if (done) {
      println(TextColors.yellow(line))
      return@synchronized
    }
    if (plain) {
      println(line)
      return@synchronized
    }
    clearPrevious()
    println(TextColors.yellow(line))
    refresh(final = false)
  }

  override fun close() {
    TraceSink.setConsumer(null)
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
    val rendered = terminal.render(body) + "\n"
    print(rendered)
    lastRenderedLines = rendered.count { it == '\n' }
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
    val title = "Task ${taskId ?: "<pending>"}"

    val rawLines = buildList {
      addAll(buildActivityBlock(final).split('\n'))
      if (hasErrors) {
        addAll(buildCategoryLines(errors!!.countsByCategory).split('\n'))
      }
    }
    val padded = rawLines.joinToString("\n") { padToWidth(it) }
    return terminal.render(
      Panel(padded, title = title, expand = false, titleAlign = TextAlign.LEFT)
    )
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
    val elapsedSec = (System.currentTimeMillis() - startedAtMs) / 1000
    val elapsed = formatDuration(elapsedSec)

    val activityLeft = buildString {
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
        if (progress.phase == IterationPhase.FEDERATE) {
          append("  ").append("${progress.submissionsReceived}/${progress.submissionsExpected}")
        }
        append("  ").append("$overallPct%")
      }
    }
    // Right-align elapsed at the panel's right border by padding the gap.
    val visibleLeft = ANSI_REGEX.replace(activityLeft, "").length
    val gap = (targetWidth - visibleLeft - elapsed.length).coerceAtLeast(2)
    val activityLine = activityLeft + " ".repeat(gap) + TextColors.gray(elapsed)

    // Bar fills the full content width and is shown from the start — tool phases
    // (compile/start-env/upload) advance it discretely before workflow progress arrives.
    return activityLine + "\n" + renderProgressBar(overallPct, targetWidth)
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
    val label = toolPhaseLabel
    if (label != null) {
      return TOOL_PHASE_BASES.entries.firstOrNull { label.startsWith(it.key) }?.value ?: 0
    }
    // Task created, waiting for first status — pin the bar at the tool-phase
    // budget so it doesn't briefly drop to 0% between upload and INIT.
    if (taskId != null) return TOOL_PHASE_BUDGET
    return 0
  }

  private fun buildCategoryLines(counts: Map<ErrorCategory, Int>): String {
    if (counts.isEmpty()) return ""
    return counts.entries
      .sortedWith(compareByDescending<Map.Entry<ErrorCategory, Int>> { it.value }.thenBy { it.key.name })
      .joinToString("\n") { (cat, count) -> TextColors.red("${cat.name}: $count") }
  }

  private fun renderProgressBar(percentage: Int, width: Int): String {
    // Full-cell resolution with `━` for both filled (green) and empty (gray) cells.
    // The half-cell `╸` (HEAVY LEFT) variant left the right half of its cell as
    // terminal background, which some fonts render as a visible gap between green
    // and gray segments — drop it for a continuous line.
    val filled = (percentage.coerceIn(0, 100).toDouble() / 100 * width).toInt().coerceAtMost(width)
    val empty = width - filled
    return TextColors.green("━".repeat(filled)) + TextColors.gray("━".repeat(empty))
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
