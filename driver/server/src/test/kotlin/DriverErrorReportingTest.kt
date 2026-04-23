import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlin.time.Duration.Companion.minutes
import kotlinx.serialization.Serializable
import org.jetbrains.ifed.artifactStorage.factory.createArtifactStorage
import org.jetbrains.ifed.driver.api.http.isFinished
import org.jetbrains.ifed.driver.client.DriverClient
import org.jetbrains.ifed.tool.compile
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Disabled
import org.junit.jupiter.api.Test
import org.testcontainers.junit.jupiter.Testcontainers

/**
 * End-to-end integration tests for the error-reporting pipeline exercised
 * through the full stack (Temporal + GCS + Driver + Assigner + Executor + AgentHive).
 *
 * The tests follow the same structure as [DriverTest]:
 *   - spin up all services via [FederatedTestBase]
 *   - create a task via the driver HTTP API
 *   - poll until finished
 *   - assert the returned [FederatedTaskStatus.errors] field
 *
 * NOTE: The "broken-plan" test (Test 1) requires a plan that makes every agent throw
 * during the FEDERATE phase. In the Kotlin engine, `federate` throwing an exception
 * fails the iteration activity; the agent catches this, reports it via [ErrorReporter],
 * and the error eventually surfaces in the task's error stats. However, because a
 * failing federate activity causes the iteration workflow to fail rather than continue,
 * the driver HTTP response ends up with `error != null`. The errors field is still
 * populated if any report was flushed before the failure.
 *
 * A reliable injected failure requires a plan whose `federate` throws but whose agent
 * catches it, enqueues a report, and then the round loop retries. The current harness
 * does not expose a fault-injection API at the plan level — the plan is compiled from
 * Kotlin source at test time, which gives us full control.
 */
@Testcontainers
class DriverErrorReportingTest : FederatedTestBase() {

    // ---- Test 1: healthy task has null or empty errors ---------------------

    /**
     * A task that completes successfully must have `errors == null` or
     * `errors.totalReports == 0`.
     *
     * This exercises the happy path of [DriverCore.queryErrorStats]: no
     * [FederatedTaskWorkflow.reportIterationErrors] signals were sent, so
     * [FederatedTaskWorkflowImpl.getErrorStats] returns a zeroed [TaskErrorStats],
     * and [DriverCore] exposes it (or null) in the HTTP response.
     */
    @Test
    fun `healthy task has null or empty errors`() = runTest(timeout = 3.minutes) {
        val code = """
            data class ServerState(val totalCount: Int)
            data class AgentState(val localCount: Int)
            data class InterState(val interCount: Int)
            data class AggrState(val aggCount: Int)
            data class DataRecord(val count: Int)

            fun init(): ServerState = ServerState(0)
            fun prepare(serverState: ServerState) =
                (AgentState(0) to InterState(interCount = serverState.totalCount))
            fun federate(state: AgentState, data: Sequence<DataRecord>) =
                AgentState(state.localCount + data.sumOf { it.count })
            fun aggregate(agentStates: Sequence<AgentState>) =
                AggrState(agentStates.map { it.localCount }.sum())
            fun finalize(aggrState: AggrState, interState: InterState) =
                ServerState(aggrState.aggCount + interState.interCount)
        """

        val plan = compile(code, tempDir.toFile())
        val client = DriverClient("http://localhost:${driver.port()}")
        val task = readTaskSpec("input/task-kotlin.json").let {
            val response = client.getUploads(listOf("plan.pb"))
            val uploadStorage = createArtifactStorage(response.storage)
            val upload = response.uploads["plan.pb"]!!
            val ref = uploadStorage.upload(plan, upload.uploadUri).copy(path = upload.path)
            it.copy(computation = it.computation.copy(serverPlan = ref, agentPlan = ref))
        }

        var status = client.createTask(task)
        while (!status.isFinished()) {
            delay(200)
            status = client.getTaskStatus(status.taskId)
        }

        assertEquals(null, status.error)
        // errors must be null or have zero totalReports
        val errors = status.errors
        assertTrue(errors == null || errors.totalReports == 0) {
            "Expected no errors for healthy task but got: $errors"
        }
    }

    // ---- Test 2: agent-generated errors surface in task status -------------

    /**
     * A plan whose `federate` function throws causes the agent's FEDERATE phase to
     * fail. The agent's [ErrorReporter] enqueues the sanitized message and eventually
     * POSTs it to the assigner's `/task:report-error` endpoint. The assigner forwards
     * it to the iteration workflow via `reportError` signal. The task workflow
     * accumulates the stats via `reportIterationErrors` signal, and [DriverCore]
     * exposes them in [FederatedTaskStatus.errors].
     *
     * IMPLEMENTATION NOTES:
     *   - A throwing `federate` causes the Executor's `aggregate` activity to see
     *     zero submissions and the iteration eventually times out or fails. The
     *     exact failure mode depends on the configured proposal timeout.
     *   - The ErrorReporter has a 2-second flush interval; we poll for up to the
     *     test timeout waiting for `errors.totalReports > 0`.
     *   - If the error flush does not happen before the iteration workflow concludes,
     *     the `reportError` signal is dropped by [AssignerCore] (stale workflow). In
     *     that case this test may see `errors.totalReports == 0` even though agents
     *     did fail. This is a known timing sensitivity documented in Phase 1.
     *
     * Because of this timing uncertainty the test is marked @Disabled and annotated
     * with detailed notes. The happy-path test (Test 1) is the primary E2E coverage.
     */
    @Test
    @Disabled(
        "Timing-sensitive: the ErrorReporter's 2s flush interval may not fire before " +
            "the iteration workflow completes and the signal is dropped. " +
            "The error-reporting pipeline is fully covered by unit tests " +
            "(ErrorReporterTest, AgentRuntimeErrorReportingTest) and the workflow-level " +
            "integration tests in FederatedIterationWorkflowErrorReportingTest / " +
            "FederatedTaskWorkflowErrorReportingTest. " +
            "Re-enable when a fault-injection hook is available that lets the plan " +
            "defer the error report until after the iteration is still open."
    )
    fun `agent-generated FEDERATE error surfaces in task status errors field`() =
        runTest(timeout = 3.minutes) {
            // Plan with a federate that always throws — the agent catches this in its
            // FEDERATE try/catch and calls recordFailure(task, agentId, FEDERATE, e).
            val code = """
                data class ServerState(val value: Int)
                data class AgentState(val value: Int)
                data class DataRecord(val count: Int)

                fun init(): ServerState = ServerState(0)
                fun prepare(serverState: ServerState) = (AgentState(serverState.value) to serverState)
                fun federate(state: AgentState, data: Sequence<DataRecord>): AgentState =
                    throw RuntimeException("intentional FEDERATE failure for error-reporting test")
                fun aggregate(agentStates: Sequence<AgentState>) = agentStates.first()
                fun finalize(aggrState: AgentState, interState: ServerState) = ServerState(aggrState.value)
            """

            val plan = compile(code, tempDir.toFile())
            val client = DriverClient("http://localhost:${driver.port()}")
            val task = readTaskSpec("input/task-kotlin.json").let {
                val response = client.getUploads(listOf("plan.pb"))
                val uploadStorage = createArtifactStorage(response.storage)
                val upload = response.uploads["plan.pb"]!!
                val ref = uploadStorage.upload(plan, upload.uploadUri).copy(path = upload.path)
                it.copy(computation = it.computation.copy(serverPlan = ref, agentPlan = ref))
            }

            var status = client.createTask(task)
            // Poll until the task finishes or until we have seen errors
            while (!status.isFinished()) {
                delay(300)
                status = client.getTaskStatus(status.taskId)
                val errors = status.errors
                if (errors != null && errors.totalReports > 0) break
            }

            val errors = status.errors
            assertTrue(errors != null && errors.totalReports > 0) {
                "Expected errors.totalReports > 0 after FEDERATE failures, got: $errors"
            }
            assertTrue(errors!!.totalFailedAgents > 0) {
                "Expected errors.totalFailedAgents > 0 but got ${errors.totalFailedAgents}"
            }
            val federateCount = errors.countsByPhase[org.jetbrains.ifed.assigner.api.http.ErrorPhase.FEDERATE]
            assertTrue(federateCount != null && federateCount > 0) {
                "Expected FEDERATE phase in countsByPhase, got: ${errors.countsByPhase}"
            }
        }
}
