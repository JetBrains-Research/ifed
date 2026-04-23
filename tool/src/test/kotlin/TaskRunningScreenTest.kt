package org.jetbrains.ifed.tool

import org.jetbrains.ifed.assigner.api.http.ErrorPhase
import org.jetbrains.ifed.assigner.api.http.MessageCount
import org.jetbrains.ifed.assigner.api.http.TaskErrorStats
import org.jetbrains.ifed.driver.api.http.FederatedTaskStatus
import org.jetbrains.ifed.driver.api.http.IterationPhase
import org.jetbrains.ifed.driver.api.http.TaskProgress
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import kotlin.test.assertContains
import kotlin.test.assertFalse

/**
 * Unit tests for [TaskRunningScreen] exercising the plain=true (non-TTY) rendering path.
 *
 * Plain mode is deterministic: no Mordant animation, no cursor movement beyond the
 * single-line carriage-return on render(). finalize() emits the final progress line
 * followed by plain println() error summary lines.
 */
class TaskRunningScreenTest {

  private lateinit var capturedOut: ByteArrayOutputStream
  private lateinit var originalOut: PrintStream

  @BeforeEach
  fun redirectStdout() {
    originalOut = System.out
    capturedOut = ByteArrayOutputStream()
    System.setOut(PrintStream(capturedOut))
  }

  @AfterEach
  fun restoreStdout() {
    System.setOut(originalOut)
  }

  // ---- helpers ----------------------------------------------------------

  private fun captured(): String = capturedOut.toString(Charsets.UTF_8)

  /** Remove ANSI CSI sequences (ESC followed by [ ... letter) from output. */
  private fun stripAnsi(s: String): String {
    val escCode = 0x1B.toChar()
    return s.replace(Regex("${Regex.escape(escCode.toString())}\\[[0-9;]*[A-Za-z]"), "")
  }

  private fun makeStatus(
    taskId: String = "t-123",
    phase: IterationPhase = IterationPhase.FEDERATE,
    currentIteration: Long = 2L,
    totalIterations: Long = 5L,
    submissionsReceived: Int = 3,
    submissionsExpected: Int = 10,
    percentage: Int = 40,
    errors: TaskErrorStats? = null,
  ): FederatedTaskStatus = FederatedTaskStatus(
    taskId = taskId,
    result = null,
    error = null,
    progress = TaskProgress(
      currentIteration = currentIteration,
      totalIterations = totalIterations,
      phase = phase,
      submissionsReceived = submissionsReceived,
      submissionsExpected = submissionsExpected,
      percentage = percentage,
    ),
    errors = errors,
  )

  private fun makeErrors(
    totalReports: Int = 7,
    totalFailedAgents: Int = 3,
    phases: Map<ErrorPhase, Int> = mapOf(ErrorPhase.FEDERATE to 5, ErrorPhase.PROPOSE to 2),
    topMessages: List<MessageCount> = listOf(
      MessageCount("connection refused", ErrorPhase.FEDERATE, 4),
      MessageCount("timeout", ErrorPhase.PROPOSE, 2),
    ),
  ) = TaskErrorStats(
    totalReports = totalReports,
    totalFailedAgents = totalFailedAgents,
    countsByPhase = phases,
    perIteration = emptyList(),
    topMessages = topMessages,
  )

  // ---- render() in plain mode: basic content ----------------------------

  @Test
  fun `render in plain mode includes iteration info`() {
    val screen = TaskRunningScreen("t-123", plain = true)
    screen.render(makeStatus(currentIteration = 2L, totalIterations = 5L))
    val out = stripAnsi(captured())
    assertContains(out, "2")
    assertContains(out, "5")
  }

  @Test
  fun `render in plain mode includes phase name`() {
    val screen = TaskRunningScreen("t-123", plain = true)
    screen.render(makeStatus(phase = IterationPhase.AGGREGATE))
    val out = stripAnsi(captured())
    assertContains(out, "AGGREGATE")
  }

  @Test
  fun `render in plain mode includes percentage`() {
    val screen = TaskRunningScreen("t-123", plain = true)
    screen.render(makeStatus(percentage = 60))
    val out = stripAnsi(captured())
    assertContains(out, "60%")
  }

  @Test
  fun `render in plain mode includes error counts when errors present`() {
    val screen = TaskRunningScreen("t-123", plain = true)
    val status = makeStatus(errors = makeErrors(totalReports = 7, totalFailedAgents = 3))
    screen.render(status)
    val out = stripAnsi(captured())
    assertContains(out, "errors=7")
    assertContains(out, "agents=3")
  }

  @Test
  fun `render in plain mode shows no error section when errors null`() {
    val screen = TaskRunningScreen("t-123", plain = true)
    screen.render(makeStatus(errors = null))
    val out = stripAnsi(captured())
    assertFalse(out.contains("errors="), "No error section when errors is null, got: $out")
  }

  @Test
  fun `render in plain mode shows no error section when totalReports is zero`() {
    val screen = TaskRunningScreen("t-123", plain = true)
    val emptyErrors = makeErrors(totalReports = 0, totalFailedAgents = 0)
    screen.render(makeStatus(errors = emptyErrors))
    val out = stripAnsi(captured())
    assertFalse(out.contains("errors="), "No error section when totalReports=0, got: $out")
  }

  // ---- finalize() in plain mode: error summary --------------------------

  @Test
  fun `finalize in plain mode prints Errors header when errors present`() {
    val screen = TaskRunningScreen("t-finalize", plain = true)
    val status = makeStatus(errors = makeErrors())
    screen.finalize(status)
    val out = captured()
    assertContains(out, "Errors")
  }

  @Test
  fun `finalize in plain mode prints totalReports`() {
    val screen = TaskRunningScreen("t-finalize", plain = true)
    screen.finalize(makeStatus(errors = makeErrors(totalReports = 7)))
    val out = captured()
    assertContains(out, "total=7")
  }

  @Test
  fun `finalize in plain mode prints totalFailedAgents`() {
    val screen = TaskRunningScreen("t-finalize", plain = true)
    screen.finalize(makeStatus(errors = makeErrors(totalFailedAgents = 3)))
    val out = captured()
    assertContains(out, "agents=3")
  }

  @Test
  fun `finalize in plain mode prints phase names from countsByPhase`() {
    val screen = TaskRunningScreen("t-finalize", plain = true)
    screen.finalize(makeStatus(errors = makeErrors(
      phases = mapOf(ErrorPhase.FEDERATE to 5, ErrorPhase.PROPOSE to 2)
    )))
    val out = captured()
    assertContains(out, "FEDERATE")
    assertContains(out, "PROPOSE")
  }

  @Test
  fun `finalize in plain mode prints top message text`() {
    val screen = TaskRunningScreen("t-finalize", plain = true)
    screen.finalize(makeStatus(errors = makeErrors(
      topMessages = listOf(MessageCount("connection refused", ErrorPhase.FEDERATE, 4))
    )))
    val out = captured()
    assertContains(out, "connection refused")
  }

  @Test
  fun `finalize in plain mode includes phase in top messages`() {
    val screen = TaskRunningScreen("t-finalize", plain = true)
    screen.finalize(makeStatus(errors = makeErrors(
      topMessages = listOf(MessageCount("timeout", ErrorPhase.PROPOSE, 2))
    )))
    val out = captured()
    assertContains(out, "PROPOSE")
  }

  @Test
  fun `finalize in plain mode includes count multiplier`() {
    val screen = TaskRunningScreen("t-finalize", plain = true)
    screen.finalize(makeStatus(errors = makeErrors(
      topMessages = listOf(MessageCount("timeout", ErrorPhase.PROPOSE, 99))
    )))
    val out = captured()
    assertContains(out, "x99")
  }

  @Test
  fun `finalize in plain mode shows no error section when errors is null`() {
    val screen = TaskRunningScreen("t-no-err", plain = true)
    screen.finalize(makeStatus(errors = null))
    val out = captured()
    assertFalse(out.contains("Errors:"), "No error section when errors is null, got: $out")
  }

  @Test
  fun `finalize in plain mode shows no error section when totalReports is zero`() {
    val screen = TaskRunningScreen("t-no-err", plain = true)
    screen.finalize(makeStatus(errors = makeErrors(
      totalReports = 0, totalFailedAgents = 0, topMessages = emptyList()
    )))
    val out = captured()
    assertFalse(out.contains("Errors:"), "No error section for zero reports, got: $out")
  }

  // ---- error summary lines contain no ANSI escape sequences (ESC = 0x1B) ---

  @Test
  fun `finalize error summary lines contain no ANSI escape sequences`() {
    val screen = TaskRunningScreen("t-ansi", plain = true)
    screen.finalize(makeStatus(errors = makeErrors()))
    val out = captured()
    // printPlainErrorSummary uses println() -- these lines must be pure text.
    // Split on newline; skip the first segment (the carriage-return progress line).
    val lines = out.split("\n").drop(1)
    val errorLines = lines.filter { it.startsWith("Errors") || it.startsWith("  ") }
    val escCode = 0x1B.toChar()
    for (line in errorLines) {
      assertFalse(
        line.contains(escCode),
        "ANSI escape (0x1B) found in plain error summary line: '$line'"
      )
    }
  }

  // ---- top messages limit -----------------------------------------------

  @Test
  fun `finalize plain mode shows at most 5 top messages`() {
    val many = (1..10).map { MessageCount("msg $it", ErrorPhase.FEDERATE, it) }
    val screen = TaskRunningScreen("t-top5", plain = true)
    screen.finalize(makeStatus(errors = makeErrors(topMessages = many)))
    val out = captured()
    // Only messages 1..5 should appear (take(5) in printPlainErrorSummary)
    assertContains(out, "msg 1")
    assertContains(out, "msg 5")
    // message 6 should NOT appear
    assertFalse(out.contains("msg 6"), "More than 5 messages shown, got: $out")
  }
}
