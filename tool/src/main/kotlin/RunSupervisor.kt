package org.jetbrains.ifed.tool

import org.slf4j.LoggerFactory
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Supervises a wrapped Python script: injects the resolved endpoint + reporting capability,
 * owns every task the script reports, and cleans up in a fixed order on exit or interruption.
 *
 * Shutdown ladder (both normal exit and first Ctrl-C): stop/signal the child process group,
 * wait 10s, cancel known tasks, wait 10s, escalate cancellation, then stop an owned simulation.
 * Exit-code precedence is a pure function (computeExitCode).
 */
class RunSupervisor(
  private val target: RunTarget,
  private val python: java.nio.file.Path,
  private val script: java.nio.file.Path,
  private val scriptArgs: List<String>,
  private val reporting: RunReportingServer,
  private val screen: RunScreen,
) {
  companion object {
    private val log = LoggerFactory.getLogger(RunSupervisor::class.java)
    const val GRACE_MILLIS = 10_000L

    /**
     * Exit-code precedence: an interrupt returns 130; a nonzero child code is preserved even if
     * cleanup fails; a clean child (0) with unfinished tasks (or a cleanup failure) returns 1.
     */
    fun computeExitCode(childExit: Int, unfinishedTasks: Int, interrupted: Boolean, cleanupFailed: Boolean): Int {
      if (interrupted) return 130
      if (childExit != 0) return childExit
      if (unfinishedTasks > 0) return 1
      if (cleanupFailed) return 1
      return 0
    }
  }

  // taskId -> finished (completed or cancelled)
  private val tasks = ConcurrentHashMap<String, Boolean>()
  private val interrupted = AtomicBoolean(false)
  @Volatile private var cleanupFailed = false
  @Volatile private var child: Process? = null
  @Volatile private var runnerThread: Thread? = null

  /** Run the child to completion (or until interrupted) and return the process exit code. */
  fun run(): Int {
    reporting.start(onEvent = ::onEvent, onMetric = { screen.metric(it) })

    val command = buildList {
      add(python.toString())
      add(script.toString())
      addAll(scriptArgs)
    }
    val builder = ProcessBuilder(command)
    builder.environment().apply {
      remove("IFED_SERVER") // never inherit; we inject the resolved target
      put("IFED_SERVER", target.endpoint)
      put("IFED_RUN_REPORT", reporting.endpoint)
      put("IFED_RUN_TOKEN", reporting.token)
      put("IFED_RUN_ACTIVE", "1")
    }
    screen.attach(builder)

    val process = builder.start()
    child = process
    screen.onChildStarted(process)

    val childExit = try {
      runnerThread = Thread.currentThread()
      if (interrupted.get()) 130 else process.waitFor()
    } catch (e: InterruptedException) {
      interrupted.set(true)
      130
    } finally {
      runnerThread = null
    }

    val unfinished = shutdown(childExit)
    val exit = computeExitCode(childExit, unfinished, interrupted.get(), cleanupFailed)
    screen.finalize(exit, unfinished, cleanupFailed)
    return exit
  }

  /** Wake the runner after the first Ctrl-C so it can execute the shutdown ladder once. */
  fun interrupt() {
    if (interrupted.compareAndSet(false, true)) {
      runnerThread?.interrupt()
    }
  }

  private fun shutdown(childExit: Int): Int {
    val proc = child
    if (proc != null && proc.isAlive) {
      stopChildTree(proc)
      proc.waitFor(GRACE_MILLIS, TimeUnit.MILLISECONDS)
    }
    val unfinished = tasks.entries.filter { !it.value }.map { it.key }
    if (unfinished.isNotEmpty()) {
      log.info("Cancelling {} unfinished task(s)", unfinished.size)
      unfinished.forEach { runCatchingCleanup { target.cancel(it, force = false) } }
      sleepQuietly(GRACE_MILLIS)
      // Escalate: force-cancel anything the driver still reports as ours.
      unfinished.forEach { runCatchingCleanup { target.cancel(it, force = true) } }
    }
    // SIGKILL escalation: a child that ignored SIGTERM (still alive after the grace above) must not
    // be orphaned when this JVM exits. Force-kill the whole descendant tree before stopping the
    // owned simulation. This is the terminal rung of the SIGTERM -> grace -> SIGKILL ladder.
    if (proc != null && proc.isAlive) {
      log.info("Child still alive after grace; force-killing the process tree")
      forceKillChildTree(proc)
      if (!proc.waitFor(GRACE_MILLIS, TimeUnit.MILLISECONDS)) {
        cleanupFailed = true
        log.warn("Child process tree did not terminate after force-kill")
      }
    }
    if (target.ownsSimulation) {
      runCatchingCleanup { target.close() }
    }
    return unfinished.size
  }

  private fun stopChildTree(process: Process) {
    // POSIX: signal the whole descendant tree, parent last (graceful SIGTERM).
    process.descendants().forEach { it.destroy() }
    process.destroy()
  }

  private fun forceKillChildTree(process: Process) {
    // POSIX SIGKILL: the descendant tree, parent last. Unconditional — a survivor here is a leak.
    process.descendants().forEach { runCatchingCleanup { it.destroyForcibly() } }
    runCatchingCleanup { process.destroyForcibly() }
  }

  private fun onEvent(type: String, event: Map<String, Any?>): RunReportReply {
    val taskId = event["taskId"] as? String
    return when (type) {
      "task-create-intent" -> {
        val endpoint = event["endpoint"] as? String
        if (endpoint != null && EndpointIdentity.conflict(endpoint, target.endpoint)) {
          RunReportReply.Nack("endpoint-mismatch")
        } else {
          if (taskId != null) tasks.putIfAbsent(taskId, false)
          RunReportReply.Ack
        }
      }
      "task-created" -> {
        if (taskId != null) tasks.putIfAbsent(taskId, false)
        screen.onTaskUpdate(taskId, type, event)
        RunReportReply.Ack
      }
      "task-completed", "task-cancelled" -> {
        if (taskId != null) tasks[taskId] = true
        screen.onTaskUpdate(taskId, type, event)
        RunReportReply.Ack
      }
      "round-submitted", "round-ready" -> {
        screen.onTaskUpdate(taskId, type, event)
        RunReportReply.Ack
      }
      else -> RunReportReply.Ack
    }
  }

  private fun runCatchingCleanup(action: () -> Unit) {
    try {
      action()
    } catch (e: Exception) {
      cleanupFailed = true
      log.warn("cleanup step failed: {}", e.message)
    }
  }

  private fun sleepQuietly(millis: Long) {
    try {
      Thread.sleep(millis)
    } catch (e: InterruptedException) {
      Thread.currentThread().interrupt()
    }
  }
}
