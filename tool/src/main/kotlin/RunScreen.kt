package org.jetbrains.ifed.tool

import com.github.ajalt.mordant.rendering.TextAlign
import com.github.ajalt.mordant.rendering.TextColors
import com.github.ajalt.mordant.rendering.TextStyles
import com.github.ajalt.mordant.terminal.Terminal
import com.github.ajalt.mordant.widgets.Panel
import java.io.InputStream
import java.io.InputStreamReader
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Renders `ifed run` supervisor status.
 *
 * Two modes, chosen by `--plain` and TTY detection:
 *   - **Plain** (non-TTY, `--plain`, IDE run consoles, `TERM=dumb`): the child's stdout/stderr are
 *     forwarded byte-for-byte to the original streams (nothing is dropped), and stable `[ifed]`
 *     status lines go to stderr. This is the historical Step-5 behaviour.
 *   - **Rich** (interactive TTY): the child's streams are piped into a sanitized, bounded tail and
 *     a Mordant panel is redrawn in place — an overview row per task plus a detail block (status +
 *     recent output) for the most-recently-changed task. Escape sequences from the child cannot
 *     reach the terminal (they are stripped by [RunTailBuffer]).
 *
 * The state machine lives in [RunScreenModel]; this class only wires streams, drives the ticker,
 * and styles the frame.
 */
class RunScreen(
  private val plain: Boolean,
  header: RunHeader,
) {
  private val model = RunScreenModel(header)
  private val terminal: Terminal = Terminal()
  private val pretty: Boolean = !plain &&
    terminal.terminalInfo.interactive &&
    !isJetBrainsRunConsole() &&
    System.getenv("TERM") != "dumb"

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
  @Volatile private var done = false

  private val pumps = mutableListOf<Thread>()
  private val tickerExecutor: ScheduledExecutorService? = if (pretty) {
    Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "ifed-run-ui").apply { isDaemon = true } }
  } else null
  private var tickerHandle: ScheduledFuture<*>? = null

  private val lock = Any()

  private companion object {
    private const val ESC = "\u001B"
  }

  /** Wire the child's stdio. Plain forwards bytes; rich pipes stdout/stderr into the tail. */
  fun attach(builder: ProcessBuilder) {
    if (pretty) {
      builder.redirectOutput(ProcessBuilder.Redirect.PIPE)
      builder.redirectError(ProcessBuilder.Redirect.PIPE)
      builder.redirectInput(ProcessBuilder.Redirect.INHERIT)
    } else {
      builder.redirectOutput(ProcessBuilder.Redirect.INHERIT)
      builder.redirectError(ProcessBuilder.Redirect.INHERIT)
      builder.redirectInput(ProcessBuilder.Redirect.INHERIT)
    }
  }

  fun onChildStarted(process: Process) {
    if (!pretty) {
      status("running script (pid ${process.pid()})")
      return
    }
    pumps += pump(ChildStream.STDOUT, process.inputStream)
    pumps += pump(ChildStream.STDERR, process.errorStream)
    tickerHandle = tickerExecutor?.scheduleAtFixedRate(
      { synchronized(lock) { if (!done) refresh(final = false) } },
      0L, 150L, TimeUnit.MILLISECONDS,
    )
  }

  fun onTaskUpdate(taskId: String?, type: String, event: Map<String, Any?>) {
    model.onTaskUpdate(taskId, type, event)
    if (!pretty) {
      when (type) {
        "task-created" -> status("task $taskId created")
        "task-completed" -> status("task $taskId completed")
        "task-cancelled" -> status("task $taskId cancelled")
        "round-submitted" -> status("task $taskId round ${event["round"]} submitted")
        "round-ready" -> status("task $taskId round ${event["round"]} ready")
      }
    }
    // In rich mode the ticker picks the change up on its next tick.
  }

  fun metric(event: Map<String, Any?>) {
    // Optional application metrics are not surfaced by the supervisor screen.
  }

  fun finalize(exit: Int, unfinishedTasks: Int, cleanupFailed: Boolean) {
    if (pretty) {
      tickerHandle?.cancel(false)
      pumps.forEach { it.join(2_000) }
      model.flushOutput()
      synchronized(lock) {
        done = true
        refresh(final = true)
      }
      tickerExecutor?.shutdown()
    }
    if (unfinishedTasks > 0) status("$unfinishedTasks task(s) were unfinished and were cancelled")
    if (cleanupFailed) status("cleanup encountered errors (see logs)")
    status("exit $exit")
  }

  // ---- rich rendering ----

  private fun pump(stream: ChildStream, ins: InputStream): Thread {
    val t = Thread({
      val reader = InputStreamReader(ins, Charsets.UTF_8)
      val buf = CharArray(4096)
      try {
        while (true) {
          val n = reader.read(buf)
          if (n < 0) break
          model.appendOutput(stream, String(buf, 0, n))
        }
      } catch (e: Exception) {
        // stream closed as the child exits — stop draining.
      }
    }, "ifed-run-pump-${stream.name.lowercase()}")
    t.isDaemon = true
    t.start()
    return t
  }

  private fun refresh(final: Boolean) {
    clearPrevious()
    val body = buildRichBody(final)
    val rendered = terminal.render(Panel(body, expand = false, titleAlign = TextAlign.LEFT)) + "\n"
    print(rendered)
    System.out.flush()
    lastRenderedLines = rendered.count { it == '\n' }
    if (!final) spinnerIndex = (spinnerIndex + 1) % spinnerFrames.size
  }

  private fun clearPrevious() {
    if (lastRenderedLines == 0) return
    print("${ESC}[${lastRenderedLines}A${ESC}[0J")
    lastRenderedLines = 0
  }

  private fun buildRichBody(final: Boolean): String {
    val header = model.header
    val spinner = when {
      final -> TextColors.green("[done]")
      else -> spinnerFrames[spinnerIndex]
    }
    val sb = StringBuilder()
    sb.append(spinner).append("  ")
      .append(TextStyles.bold("ifed run")).append("  ")
      .append(TextColors.cyan(header.mode)).append("  ")
      .append(TextColors.gray(header.endpoint)).append("  ")
      .append(header.script).append('\n')

    val rows = model.snapshotTasks()
    if (rows.isEmpty()) {
      sb.append(TextColors.gray("  (no tasks reported yet)")).append('\n')
    } else {
      for (r in rows) {
        val state = colorizeState(r.state)
        sb.append("  ")
          .append(TextColors.gray("#${r.order}")).append("  ")
          .append(r.id).append("  ")
          .append(state).append("  ")
          .append(TextColors.gray("round ${r.lastRound ?: "-"}")).append("  ")
          .append(TextColors.gray("${r.ready}/${r.submitted}"))
          .append('\n')
      }
    }

    val recent = model.recent()
    if (recent != null) {
      sb.append('\n').append(TextStyles.bold("── ${recent.id} ──")).append('\n')
      val (shown, hidden) = model.detailTail()
      if (hidden > 0) sb.append(TextColors.gray("  … $hidden earlier line(s) hidden")).append('\n')
      for (line in shown) {
        if (line.stream == ChildStream.STDERR) {
          sb.append(TextColors.red("E ")).append(TextColors.red(line.text)).append('\n')
        } else {
          sb.append("  ").append(line.text).append('\n')
        }
      }
    }
    return sb.toString().trimEnd('\n')
  }

  private fun colorizeState(state: RunTaskState): String = when (state) {
    RunTaskState.CREATED -> TextColors.gray(state.label)
    RunTaskState.RUNNING -> TextColors.cyan(state.label)
    RunTaskState.COMPLETED -> TextColors.green(state.label)
    RunTaskState.CANCELLED -> TextColors.yellow(state.label)
  }

  private fun status(message: String) {
    System.err.println("[ifed] $message")
  }

  private fun isJetBrainsRunConsole(): Boolean {
    val bundleId = System.getenv("__CFBundleIdentifier")
    if (bundleId != null && bundleId.startsWith("com.jetbrains.")) return true
    if (System.getenv("PYCHARM_HOSTED") != null) return true
    if (System.getenv("IDEA_INITIAL_DIRECTORY") != null) return true
    if (System.getenv("INTELLIJ_ENVIRONMENT_READER") != null) return true
    return false
  }
}
