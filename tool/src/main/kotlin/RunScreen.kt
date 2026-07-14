package org.jetbrains.ifed.tool

/**
 * Renders `ifed run` supervisor status. Step 5 ships the plain renderer: the child's stdout/stderr
 * are forwarded byte-for-byte to the original streams (ordering guaranteed within each stream), and
 * stable `[ifed]` status lines go to stderr. The rich multi-task renderer lands in Step 6.
 */
class RunScreen(private val plain: Boolean) {

  /** Wire the child's stdio. Plain mode inherits the parent's streams (byte-forwarding). */
  fun attach(builder: ProcessBuilder) {
    // Rich mode (Step 6) will pipe + sanitize; for now every mode forwards bytes.
    builder.redirectOutput(ProcessBuilder.Redirect.INHERIT)
    builder.redirectError(ProcessBuilder.Redirect.INHERIT)
    builder.redirectInput(ProcessBuilder.Redirect.INHERIT)
  }

  fun onChildStarted(process: Process) {
    status("running script (pid ${process.pid()})")
  }

  fun onTaskUpdate(taskId: String?, type: String, event: Map<String, Any?>) {
    when (type) {
      "task-created" -> status("task ${taskId} created")
      "task-completed" -> status("task ${taskId} completed")
      "task-cancelled" -> status("task ${taskId} cancelled")
      "round-submitted" -> status("task ${taskId} round ${event["round"]} submitted")
      "round-ready" -> status("task ${taskId} round ${event["round"]} ready")
    }
  }

  fun metric(event: Map<String, Any?>) {
    // Optional application metrics are not surfaced in plain mode.
  }

  fun finalize(exit: Int, unfinishedTasks: Int, cleanupFailed: Boolean) {
    if (unfinishedTasks > 0) status("$unfinishedTasks task(s) were unfinished and were cancelled")
    if (cleanupFailed) status("cleanup encountered errors (see logs)")
    status("exit $exit")
  }

  private fun status(message: String) {
    System.err.println("[ifed] $message")
  }
}
