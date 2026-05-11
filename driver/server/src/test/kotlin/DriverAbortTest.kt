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
import org.junit.jupiter.api.Tag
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
 * fails the iteration activity; the agent catches this, posts the classified error
 * directly to the assigner via `AssignerApi.abort`, and the error eventually
 * surfaces in the task's error stats. However, because a failing federate activity
 * causes the iteration workflow to fail rather than continue, the driver HTTP response
 * ends up with `error != null`. The errors field is still populated if the POST
 * reached a still-open iteration workflow before the failure.
 *
 * A reliable injected failure requires a plan whose `federate` throws but whose agent
 * catches it, enqueues a report, and then the round loop retries. The current harness
 * does not expose a fault-injection API at the plan level — the plan is compiled from
 * Kotlin source at test time, which gives us full control.
 */
@Tag("big")
@Testcontainers
class DriverAbortTest : FederatedTestBase() {

    // ---- Test 1: healthy task has null or empty errors ---------------------

    /**
     * A task that completes successfully must have `errors == null` or
     * `errors.totalReports == 0`.
     *
     * This exercises the happy path of [DriverCore.queryErrorStats]: no
     * [FederatedTaskWorkflow.reportIterationAborts] signals were sent, so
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

}
