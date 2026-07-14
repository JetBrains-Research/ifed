package org.jetbrains.ifed.tool

/** Static run-level facts shown in the header of every `ifed run` frame. */
data class RunHeader(val mode: String, val endpoint: String, val script: String)

/** Lifecycle state of one supervised task, derived from the acknowledged reporting events. */
enum class RunTaskState(val label: String) {
  CREATED("created"),
  RUNNING("running"),
  COMPLETED("completed"),
  CANCELLED("cancelled");

  val finished: Boolean get() = this == COMPLETED || this == CANCELLED
}

/** An immutable snapshot of one task's display state (creation order is 1-based and stable). */
data class RunTaskDisplay(
  val order: Int,
  val id: String,
  val state: RunTaskState,
  val lastRound: Long?,
  val submitted: Int,
  val ready: Int,
)

/**
 * The pure state behind the `ifed run` screen: the ordered set of tasks the supervised script
 * reported, which one changed most recently, and a bounded tail of the child's stdout/stderr.
 *
 * It is fed by the reporting channel (task/round lifecycle events) and by the child's piped
 * output, and it renders a deterministic, escape-free plain-text frame ([renderPlainFrame]) — the
 * canonical text snapshot the golden tests assert on. The live Mordant renderer ([RunScreen], rich
 * mode) reads the same structured accessors and adds color + in-place refresh; the non-TTY/`--plain`
 * path in [RunScreen] deliberately byte-forwards the child's streams (lossless) rather than piping
 * them through this model, so [renderPlainFrame] is a test/inspection surface, not that fallback.
 *
 * All mutation and reads are synchronized: events arrive on the reporting thread, output on the
 * two stream-pump threads, and renders on the ticker thread.
 */
class RunScreenModel(
  val header: RunHeader,
  private val tail: RunTailBuffer = RunTailBuffer(),
  private val maxDetailLines: Int = 12,
) {
  private val lock = Any()
  private val tasks = LinkedHashMap<String, RunTaskDisplay>()
  private var order = 0
  private var recentId: String? = null

  /** Apply one acknowledged lifecycle event. Unknown types and null task ids are ignored. */
  fun onTaskUpdate(taskId: String?, type: String, event: Map<String, Any?>) = synchronized(lock) {
    if (taskId == null) return@synchronized
    val round = (event["round"] as? Number)?.toLong()
    val current = tasks[taskId] ?: RunTaskDisplay(++order, taskId, RunTaskState.CREATED, null, 0, 0)
    val updated = when (type) {
      "task-created" -> current
      "round-submitted" -> current.copy(state = RunTaskState.RUNNING, lastRound = round ?: current.lastRound, submitted = current.submitted + 1)
      "round-ready" -> current.copy(state = RunTaskState.RUNNING, lastRound = round ?: current.lastRound, ready = current.ready + 1)
      "task-completed" -> current.copy(state = RunTaskState.COMPLETED)
      "task-cancelled" -> current.copy(state = RunTaskState.CANCELLED)
      else -> return@synchronized
    }
    tasks[taskId] = updated
    recentId = taskId
  }

  /** Append a decoded chunk of the child's output (may contain partial lines). */
  fun appendOutput(stream: ChildStream, chunk: String) = tail.append(stream, chunk)

  /** Finalize any trailing partial output line (called once at shutdown). */
  fun flushOutput() = tail.flush()

  /** Immutable snapshot of every task in creation order. */
  fun snapshotTasks(): List<RunTaskDisplay> = synchronized(lock) { tasks.values.toList() }

  /** The task that changed most recently, or null if none has reported yet. */
  fun recent(): RunTaskDisplay? = synchronized(lock) { recentId?.let { tasks[it] } }

  /** The current bounded, sanitized output tail. */
  fun tailSnapshot(): TailSnapshot = tail.snapshot()

  /** The last `maxDetailLines` tail lines plus the total number hidden before them. */
  fun detailTail(): Pair<List<TailLine>, Int> {
    val snap = tail.snapshot()
    val from = (snap.lines.size - maxDetailLines).coerceAtLeast(0)
    val hidden = snap.droppedLines + from
    return snap.lines.subList(from, snap.lines.size).toList() to hidden
  }

  /** The run header line, e.g. `ifed run · simulate · http://localhost:8080 · main.py`. */
  fun headerLine(): String = "ifed run · ${header.mode} · ${header.endpoint} · ${header.script}"

  /**
   * A deterministic, escape-free frame: header, an aligned per-task overview table, and a detail
   * block for the most-recently-changed task (its status plus the sanitized output tail). This is
   * the canonical text snapshot the golden tests assert on and a ready text rendering of the model
   * state; the live non-TTY/`--plain` path byte-forwards instead (see the class doc).
   */
  fun renderPlainFrame(): String = synchronized(lock) {
    val sb = StringBuilder()
    sb.append(headerLine()).append('\n').append('\n')

    val rows = tasks.values.toList()
    if (rows.isEmpty()) {
      sb.append("  (no tasks reported yet)\n")
    } else {
      appendOverviewTable(sb, rows)
    }

    val recent = recentId?.let { tasks[it] }
    if (recent != null) {
      sb.append('\n')
      sb.append("── ${recent.id} ──\n")
      sb.append("  ").append(detailStatusLine(recent)).append('\n')
      appendDetailTail(sb)
    }
    sb.toString()
  }

  private fun appendOverviewTable(sb: StringBuilder, rows: List<RunTaskDisplay>) {
    val headers = listOf("#", "TASK", "STATE", "ROUND", "SUBS")
    val cells = rows.map { r ->
      listOf(
        r.order.toString(),
        r.id,
        r.state.label,
        r.lastRound?.toString() ?: "-",
        "${r.ready}/${r.submitted}",
      )
    }
    val widths = IntArray(headers.size) { col ->
      (cells.map { it[col].length } + headers[col].length).max()
    }
    fun row(values: List<String>): String =
      "  " + values.mapIndexed { i, v -> v.padEnd(widths[i]) }.joinToString("  ").trimEnd()
    sb.append(row(headers)).append('\n')
    for (c in cells) sb.append(row(c)).append('\n')
  }

  private fun detailStatusLine(t: RunTaskDisplay): String =
    "state=${t.state.label} round=${t.lastRound ?: "-"} submitted=${t.submitted} ready=${t.ready}"

  private fun appendDetailTail(sb: StringBuilder) {
    val (shown, hidden) = detailTail()
    if (hidden > 0) sb.append("  … $hidden earlier line(s) hidden\n")
    for (line in shown) {
      val gutter = if (line.stream == ChildStream.STDERR) "E " else "  "
      sb.append(gutter).append(line.text).append('\n')
    }
  }
}
