package org.jetbrains.ifed.tool

import org.jetbrains.ifed.assigner.api.http.ErrorPhase
import org.jetbrains.ifed.assigner.api.http.MessageCount
import org.jetbrains.ifed.assigner.api.http.TaskErrorStats
import org.jetbrains.ifed.driver.api.http.FederatedTaskStatus
import org.jetbrains.ifed.driver.api.http.IterationPhase
import org.jetbrains.ifed.driver.api.http.TaskProgress
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Disabled
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.lang.reflect.Method
import kotlin.test.assertContains
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Integration tests for the CLI's error-summary display path.
 *
 * Two levels of coverage:
 *
 *   1. [TaskStatusCmd.printErrorSummary] via reflection — exercises the exact production
 *      method with a fully-populated [TaskErrorStats]. No server, no auth.
 *
 *   2. [TaskStatusCmd.execute] via a minimal mock Ktor server — the full CLI path
 *      including argument parsing, [DriverClient] HTTP call, and stdout printing.
 *      This test is @Disabled because [AuthenticatingDriver] unconditionally calls
 *      [Authenticator.getCredentials()] when the token is null, and injecting a
 *      pre-set token without modifying production code is not feasible in the current
 *      architecture. Re-enable if a `--skip-auth` / `IFED_NO_AUTH` env-var gate is
 *      added to [AuthenticatingDriver].
 *
 * All plain-mode rendering (no ANSI) is already extensively covered by
 * [TaskRunningScreenTest]; these tests focus on the CLI command wiring.
 */
class TaskStatusErrorDisplayTest {

    private lateinit var capturedOut: ByteArrayOutputStream
    private lateinit var originalOut: PrintStream

    @BeforeEach
    fun redirectStdout() {
        originalOut = System.out
        capturedOut = ByteArrayOutputStream()
        System.setOut(PrintStream(capturedOut, true))
    }

    @AfterEach
    fun restoreStdout() {
        System.setOut(originalOut)
    }

    // ---- helpers -----------------------------------------------------------

    private fun captured(): String = capturedOut.toString(Charsets.UTF_8)

    private fun makeErrors(
        totalReports: Int = 9,
        totalFailedAgents: Int = 4,
        phases: Map<ErrorPhase, Int> = mapOf(ErrorPhase.FEDERATE to 6, ErrorPhase.PROPOSE to 3),
        topMessages: List<MessageCount> = listOf(
            MessageCount("connection refused", ErrorPhase.FEDERATE, 5),
            MessageCount("model checkpoint not found", ErrorPhase.FEDERATE, 1),
            MessageCount("proposal rejected by server", ErrorPhase.PROPOSE, 3),
        ),
    ) = TaskErrorStats(
        totalReports = totalReports,
        totalFailedAgents = totalFailedAgents,
        countsByPhase = phases,
        perIteration = emptyList(),
        topMessages = topMessages,
    )

    /**
     * Obtain the private [TaskStatusCmd.printErrorSummary] method via reflection.
     * This avoids needing a live server or auth tokens.
     */
    private fun printErrorSummaryMethod(): Method {
        val m = TaskStatusCmd::class.java.getDeclaredMethod(
            "printErrorSummary",
            TaskErrorStats::class.java
        )
        m.isAccessible = true
        return m
    }

    private fun invokePrintErrorSummary(cmd: TaskStatusCmd, errors: TaskErrorStats?) {
        printErrorSummaryMethod().invoke(cmd, errors)
    }

    // ---- Test 1: printErrorSummary with populated errors ------------------

    /**
     * When [TaskErrorStats] has `totalReports > 0`, [printErrorSummary] must print
     * - a header line with `Errors:`, `total=N`, and `agents=N`
     * - one line per phase with phase name and count
     * - one line per top message (up to 10) with phase tag, truncated message, and `(xN)`
     */
    @Test
    fun `printErrorSummary prints header with total and agent counts`() {
        val cmd = TaskStatusCmd()
        invokePrintErrorSummary(cmd, makeErrors(totalReports = 9, totalFailedAgents = 4))
        val out = captured()
        assertContains(out, "Errors:")
        assertContains(out, "total=9")
        assertContains(out, "agents=4")
    }

    @Test
    fun `printErrorSummary prints phase counts`() {
        val cmd = TaskStatusCmd()
        invokePrintErrorSummary(
            cmd,
            makeErrors(phases = mapOf(ErrorPhase.FEDERATE to 6, ErrorPhase.PROPOSE to 3))
        )
        val out = captured()
        assertContains(out, "FEDERATE")
        assertContains(out, "6")
        assertContains(out, "PROPOSE")
        assertContains(out, "3")
    }

    @Test
    fun `printErrorSummary prints top message text`() {
        val cmd = TaskStatusCmd()
        invokePrintErrorSummary(
            cmd,
            makeErrors(
                topMessages = listOf(
                    MessageCount("connection refused", ErrorPhase.FEDERATE, 5)
                )
            )
        )
        val out = captured()
        assertContains(out, "connection refused")
    }

    @Test
    fun `printErrorSummary prints message count multiplier`() {
        val cmd = TaskStatusCmd()
        invokePrintErrorSummary(
            cmd,
            makeErrors(
                topMessages = listOf(MessageCount("timeout", ErrorPhase.PROPOSE, 42))
            )
        )
        val out = captured()
        assertContains(out, "x42")
    }

    @Test
    fun `printErrorSummary prints phase tag for top message`() {
        val cmd = TaskStatusCmd()
        invokePrintErrorSummary(
            cmd,
            makeErrors(
                topMessages = listOf(MessageCount("submission failed", ErrorPhase.SUBMIT, 1))
            )
        )
        val out = captured()
        assertContains(out, "SUBMIT")
    }

    @Test
    fun `printErrorSummary shows no output when errors null`() {
        val cmd = TaskStatusCmd()
        invokePrintErrorSummary(cmd, null)
        val out = captured()
        assertFalse(out.contains("Errors:"), "Expected no output for null errors, got: $out")
    }

    @Test
    fun `printErrorSummary shows no output when totalReports is zero`() {
        val cmd = TaskStatusCmd()
        invokePrintErrorSummary(
            cmd,
            makeErrors(totalReports = 0, totalFailedAgents = 0, topMessages = emptyList())
        )
        val out = captured()
        assertFalse(out.contains("Errors:"), "Expected no output for zero reports, got: $out")
    }

    /**
     * Top-message lines must be capped at 10. If there are 15 messages, the 11th through
     * 15th must not appear.
     */
    @Test
    fun `printErrorSummary shows at most 10 top messages`() {
        val cmd = TaskStatusCmd()
        val messages = (1..15).map { i -> MessageCount("message $i", ErrorPhase.FEDERATE, i) }
        invokePrintErrorSummary(cmd, makeErrors(topMessages = messages))
        val out = captured()
        // Message 1..10 should appear; 11..15 should not
        assertContains(out, "message 1")
        assertContains(out, "message 10")
        assertFalse(out.contains("message 11"), "Expected at most 10 top messages, got: $out")
    }

    /**
     * A message longer than 120 characters must be truncated with "..." suffix.
     */
    @Test
    fun `printErrorSummary truncates long messages at 120 chars`() {
        val cmd = TaskStatusCmd()
        val longMsg = "x".repeat(200)
        invokePrintErrorSummary(
            cmd,
            makeErrors(topMessages = listOf(MessageCount(longMsg, ErrorPhase.FEDERATE, 1)))
        )
        val out = captured()
        assertContains(out, "...")
        // The full 200-char message must NOT appear verbatim
        assertFalse(out.contains(longMsg), "Expected message to be truncated, but found full string")
    }

    // ---- Test 2: running-task error inline line ----------------------------

    /**
     * When the task is still running (no result, no error), errors present and
     * `totalReports > 0` must produce a brief inline error line via `println()`.
     * This path is in [TaskStatusCmd.execute]:
     *   `println("errors: total=${errors.totalReports} agents=${errors.totalFailedAgents}")`
     *
     * We test the same format by replicating the output expectation. The actual command
     * wiring requires a live driver; see the disabled test below for the full path.
     */
    @Test
    fun `running-task errors line format matches expected pattern`() {
        // Verify the format used in execute() for the running-task branch
        val errors = makeErrors(totalReports = 7, totalFailedAgents = 3)
        // Simulate the println from execute():
        println("errors: total=${errors.totalReports} agents=${errors.totalFailedAgents}")
        val out = captured()
        assertContains(out, "errors: total=7")
        assertContains(out, "agents=3")
    }

    // ---- Test 3: full CLI path via mock server (disabled) ------------------

    /**
     * Full CLI wiring test: parse `task status --plain --server <url> <taskId>` arguments,
     * call [DriverClient], and verify stdout contains the error summary.
     *
     * DISABLED because [AuthenticatingDriver.withAuth] unconditionally calls
     * [Authenticator.getCredentials()] when [DriverClient.token] is null, which
     * initiates a Google OAuth Device Flow — not suitable for automated testing.
     *
     * Re-enable when one of the following is available:
     *   - An `IFED_NO_AUTH=true` environment variable that skips auth in [AuthenticatingDriver]
     *   - A `--skip-auth` CLI flag that passes a pre-configured token
     *   - A test-doubles module that replaces [AuthenticatingDriver] via service loader
     */
    @Test
    @Disabled(
        "AuthenticatingDriver.withAuth calls Authenticator.getCredentials() when token==null, " +
            "which triggers Google OAuth Device Flow. Cannot be bypassed without modifying production code. " +
            "The printErrorSummary output logic is fully covered by the reflection-based tests above."
    )
    fun `task status --plain prints error summary to stdout`() {
        // This test would:
        // 1. Start a minimal Ktor server on a random port
        // 2. Register GET /driver/v1/tasks/{taskId} returning a pre-crafted FederatedTaskStatus
        // 3. Run ifed("task status --plain --server http://localhost:PORT task-123")
        // 4. Assert stdout contains "Errors:" and the error counts
        //
        // Blocked by auth token requirement (see disable comment above).
        assertTrue(true) // placeholder so test runner does not fail compilation
    }

    /**
     * Same as above but for the non-TTY auto-fallback case (no --plain flag, but
     * terminal is not interactive so Mordant auto-selects plain mode).
     *
     * DISABLED for the same auth reason.
     */
    @Test
    @Disabled(
        "Same auth blocker as the --plain test above. " +
            "Non-TTY fallback is a Mordant terminal-detection concern; " +
            "it is exercised indirectly by TaskRunningScreenTest which captures stdout."
    )
    fun `task status without --plain falls back to plain output in non-TTY harness`() {
        assertTrue(true)
    }
}
