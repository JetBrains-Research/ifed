package org.jetbrains.ifed.tool

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.ifed.driver.api.http.DriverApi
import org.jetbrains.ifed.driver.api.http.isFinished
import org.slf4j.LoggerFactory
import sun.misc.Signal
import sun.misc.SignalHandler
import java.util.concurrent.atomic.AtomicInteger

/** Thrown from the poll loop to unwind `execute()` cleanly; caught by `Main` which owns `exitProcess`. */
class CliExit(val code: Int) : RuntimeException()

/** Inputs to the confirm-prompt decision. Kept synthetic so [decideAbort] is unit-testable. */
sealed interface AbortEvent {
  data object CtrlC : AbortEvent
  data object ConfirmYes : AbortEvent
  data object ConfirmNo : AbortEvent
}

/** What the shell should do in response to a confirm-prompt event. */
enum class AbortAction { CANCEL, EXIT_LOCAL }

/** Pure event -> action — no I/O, no side effects. */
fun decideAbort(event: AbortEvent): AbortAction = when (event) {
  AbortEvent.ConfirmYes -> AbortAction.CANCEL
  // Declining aborts nothing but still ends the local wait — Ctrl+C asked to stop watching.
  AbortEvent.ConfirmNo -> AbortAction.EXIT_LOCAL
  AbortEvent.CtrlC -> AbortAction.EXIT_LOCAL
}

class TaskAbortController(
  private val screen: TaskRunningScreen,
) : AutoCloseable {
  companion object {
    private val log = LoggerFactory.getLogger(TaskAbortController::class.java)
    private const val INT = "INT"
    private const val RED = "[31m"
    private const val RESET = "[0m"

    // How long a graceful cancel is given before escalating to force-terminate.
    private const val GRACEFUL_ABORT_TIMEOUT_MS = 10_000L
    private const val ABORT_POLL_INTERVAL_MS = 1000L

    // Safety net: after this many presses, fall back to the default JVM SIGINT so Ctrl+C always works
    // (the poll loop doesn't consume presses during pre-loop compile/upload or post-loop download/export).
    const val MAX_PRESSES_BEFORE_FORCE = 3
  }

  @Volatile
  var currentTaskId: String? = null

  private val signal = Signal(INT)
  private val previousHandler: SignalHandler
  // Total Ctrl+C presses seen; the poll loop compares against a consumed high-water mark.
  private val presses = AtomicInteger(0)
  private var consumedPresses = 0
  // Conflated: one pending wake is enough to break the poll-loop delay promptly.
  private val wake = Channel<Unit>(Channel.CONFLATED)

  init {
    previousHandler = Signal.handle(signal) { onSignal() }
  }

  // Runs on the signal thread — MUST be non-blocking: bump the counter and wake the loop, nothing else.
  private fun onSignal() {
    val count = presses.incrementAndGet()
    // Escalate to the default JVM SIGINT once presses pile up (windows the poll loop can't observe).
    if (count >= MAX_PRESSES_BEFORE_FORCE) previousHandler.handle(signal)
    wake.trySend(Unit)
  }

  /** Suspends up to [millis] but returns early if a Ctrl+C press arrives. */
  suspend fun awaitTick(millis: Long) {
    withTimeoutOrNull(millis) { wake.receive() }
  }

  /** True if a Ctrl+C press has been observed since the last consume. */
  fun pressed(): Boolean = presses.get() > consumedPresses

  private fun consumePress() {
    consumedPresses = presses.get()
  }

  // Runs on the poll-loop coroutine (never the signal thread); throws CliExit on terminal transitions.
  suspend fun handleInterrupt(driver: DriverApi) {
    consumePress()
    val taskId = currentTaskId
    // No task yet (Ctrl+C before createTask returned) -> local exit only.
    if (taskId == null) {
      println("\nExiting.")
      throw CliExit(130)
    }
    if (screen.interactive) {
      confirm(driver, taskId)
    } else {
      println()  // terminate the plain progress line before the abort message
      abort(driver, taskId)
    }
  }

  private suspend fun confirm(driver: DriverApi, taskId: String) {
    screen.pause()
    print("\n${RED}Abort${RESET} task [y/N]? ")
    System.out.flush()
    val event = readConfirm()
    when (decideAbort(event)) {
      AbortAction.CANCEL -> abort(driver, taskId)
      // Declined, or a 2nd Ctrl+C: leave the task running, exit locally.
      AbortAction.EXIT_LOCAL -> {
        println("\nTo re-attach: ifed task run <task-dir> --resume $taskId")
        throw CliExit(130)
      }
    }
  }

  // Daemon-thread stdin read raced against a 2nd Ctrl+C so the prompt stays responsive and never blocks JVM exit.
  private suspend fun readConfirm(): AbortEvent {
    val lineChannel = Channel<String?>(Channel.CONFLATED)
    Thread {
      val line = try {
        readlnOrNull()
      } catch (e: Exception) {
        log.debug("Failed to read confirm input: {}", e.message)
        null
      }
      lineChannel.trySend(line)
    }.apply { isDaemon = true; name = "ifed-confirm-read" }.start()

    while (true) {
      if (pressed()) return AbortEvent.CtrlC
      val received = lineChannel.tryReceive()
      if (received.isSuccess) {
        return when (received.getOrNull()?.trim()?.lowercase()) {
          "y", "yes" -> AbortEvent.ConfirmYes
          else -> AbortEvent.ConfirmNo
        }
      }
      awaitTick(200)
    }
  }

  private suspend fun abort(driver: DriverApi, taskId: String) {
    consumePress()
    screen.pause()
    println("Aborting task… (Ctrl+C to force)")
    var status = driver.abortTask(taskId, force = false)
    // Poll for cancellation; escalate to force on a 2nd Ctrl+C or after the graceful timeout.
    val deadline = System.currentTimeMillis() + GRACEFUL_ABORT_TIMEOUT_MS
    while (!status.cancelled && !status.isFinished()) {
      val escalate = pressed() || System.currentTimeMillis() >= deadline
      if (escalate) {
        consumePress()
        println("Force-terminating task $taskId…")
        status = driver.abortTask(taskId, force = true)
        break
      }
      awaitTick(ABORT_POLL_INTERVAL_MS)
      status = try {
        driver.getTaskStatus(taskId)
      } catch (e: Exception) {
        log.debug("Abort poll failed for {}: {}", taskId, e.message)
        status
      }
    }
    finishAborted(taskId)
  }

  private fun finishAborted(taskId: String): Nothing {
    println("Task $taskId aborted.")
    throw CliExit(130)
  }

  override fun close() {
    Signal.handle(signal, previousHandler)
  }
}
