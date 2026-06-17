import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.artifactStorage.factory.createArtifactStorage
import org.jetbrains.ifed.driver.api.http.isFinished
import org.jetbrains.ifed.driver.client.DriverClient
import org.jetbrains.ifed.tool.compile
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.testcontainers.junit.jupiter.Testcontainers
import kotlin.time.Duration.Companion.minutes

// Integration tests for the metrics pipeline surfacing through Driver + Assigner + Executor + AgentHive.
// Stage 1 wires only the PyTorch engine for metrics emission; the Kotlin engine always yields emptyMap().
// These tests verify the full transport chain (Temporal query -> DriverCore.queryMetrics ->
// FederatedTaskWorkflowImpl.getMetrics -> FederatedTaskStatus.metrics) is connected and returns
// the correct empty-sentinel for Kotlin-engine tasks without errors.
@Testcontainers
class DriverMetricsTest : FederatedTestBase() {

    private val twoIterationPlan = """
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

    // Completed Kotlin task exposes a non-null TaskMetrics with one IterationMetrics entry per iteration.
    @Test
    fun `completed kotlin task has non-null metrics with per-iteration entries`() = runTest(timeout = 3.minutes) {
        val plan = compile(twoIterationPlan, tempDir.toFile())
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

        assertEquals(null, status.error, "task must complete without error")
        assertNotNull(status.result)

        // task-kotlin.json configures 2 iterations; getMetrics must carry one entry per iteration
        val metrics = status.metrics
        assertNotNull(metrics, "metrics must be non-null (empty sentinel, never null)")
        assertEquals(2, metrics.perIteration.size,
            "expected one IterationMetrics entry per iteration, got: ${metrics.perIteration}")

        // Kotlin engine emits no metrics in Stage 1; each entry must carry an empty map
        metrics.perIteration.forEach { im ->
            assertTrue(im.metrics.isEmpty(),
                "Kotlin engine emits no metrics: iteration ${im.iteration} must have empty map, got ${im.metrics}")
        }

        // Iteration numbers must be 1-indexed and sorted
        val iterations = metrics.perIteration.map { it.iteration }
        assertEquals(listOf(1L, 2L), iterations, "per-iteration entries must be sorted 1,2")
    }

    // getMetrics query is available on a RUNNING task before it completes (metrics may be partial).
    @Test
    fun `running kotlin task metrics query does not error`() = runTest(timeout = 3.minutes) {
        val plan = compile(twoIterationPlan, tempDir.toFile())
        val client = DriverClient("http://localhost:${driver.port()}")
        val task = readTaskSpec("input/task-kotlin.json").let {
            val response = client.getUploads(listOf("plan.pb"))
            val uploadStorage = createArtifactStorage(response.storage)
            val upload = response.uploads["plan.pb"]!!
            val ref = uploadStorage.upload(plan, upload.uploadUri).copy(path = upload.path)
            it.copy(computation = it.computation.copy(serverPlan = ref, agentPlan = ref))
        }

        var status = client.createTask(task)
        var observedMetricsDuringRun = false

        while (!status.isFinished()) {
            delay(200)
            status = client.getTaskStatus(status.taskId)
            // metrics must never be null even while running
            assertNotNull(status.metrics, "metrics must be non-null sentinel while task is running")
            if (status.metrics.perIteration.isNotEmpty()) {
                observedMetricsDuringRun = true
            }
        }

        assertEquals(null, status.error)
        // After completion, final metrics must match completed-iteration count
        assertNotNull(status.metrics)
        assertEquals(2, status.metrics.perIteration.size)
    }
}
