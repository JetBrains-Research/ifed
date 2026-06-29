package org.jetbrains.ifed.tool

import org.jetbrains.ifed.assigner.api.http.ErrorCategory
import org.jetbrains.ifed.assigner.api.http.ErrorPhase
import org.jetbrains.ifed.assigner.api.http.TaskErrorStats
import org.jetbrains.ifed.driver.api.http.FederatedTaskStatus
import org.jetbrains.ifed.driver.api.http.IterationPhase
import org.jetbrains.ifed.driver.api.http.TaskProgress
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.lang.reflect.Method
import kotlin.test.assertFalse

/**
 * Integration tests for the CLI's error-summary display path.
 *
 * [TaskStatusCmd.printErrorSummary] is exercised via reflection with a fully-populated
 * [TaskErrorStats]. No server, no auth.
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
        categories: Map<ErrorCategory, Int> = mapOf(
            ErrorCategory.NETWORK to 5,
            ErrorCategory.ENGINE_CRASH to 3,
            ErrorCategory.TIMEOUT to 1,
        ),
    ) = TaskErrorStats(
        totalReports = totalReports,
        totalFailedAgents = totalFailedAgents,
        countsByPhase = phases,
        countsByCategory = categories,
        perIteration = emptyList(),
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
            makeErrors(totalReports = 0, totalFailedAgents = 0, categories = emptyMap())
        )
        val out = captured()
        assertFalse(out.contains("Errors:"), "Expected no output for zero reports, got: $out")
    }
}
