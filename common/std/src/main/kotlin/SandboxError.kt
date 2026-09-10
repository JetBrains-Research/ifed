package org.jetbrains.ifed.common.std

/**
 * The sandbox WorkerPool carries worker-side errors across the process boundary as
 * `RuntimeException("Worker execution failed: <SimpleName>: <message>[ at <file>:<line>]")`.
 */
object SandboxError {

  const val WORKER_EXEC_PREFIX = "Worker execution failed: "

  data class Inner(val typeName: String, val message: String)

  fun parse(e: Throwable): Inner? {
    if (e::class.java != RuntimeException::class.java) return null
    val msg = e.message ?: return null
    if (!msg.startsWith(WORKER_EXEC_PREFIX)) return null
    val rest = msg.removePrefix(WORKER_EXEC_PREFIX)
    val sep = rest.indexOf(": ")
    if (sep <= 0) return null
    return Inner(rest.substring(0, sep), rest.substring(sep + 2))
  }

  // Worker-pool startup/liveness failures (WorkerPool / ProcessWorkerRuntime).
  fun isWorkerLivenessMessage(msg: String): Boolean =
    msg.contains("All workers are dead") ||
      (msg.contains("Worker") &&
        (msg.contains("not started") || msg.contains("failed to become ready") || msg.contains("before becoming ready")))
}
