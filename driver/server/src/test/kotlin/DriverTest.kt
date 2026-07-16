import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.ExperimentalSerializationApi
import kotlin.time.Duration.Companion.minutes
import kotlinx.serialization.Serializable
import kotlinx.serialization.protobuf.ProtoBuf
import org.jetbrains.ifed.artifactStorage.factory.createArtifactStorage
import org.jetbrains.ifed.driver.api.http.IterationPhase
import org.jetbrains.ifed.driver.api.http.RoundInputRequest
import org.jetbrains.ifed.driver.api.http.TaskProgress
import org.jetbrains.ifed.driver.api.http.TaskState
import org.jetbrains.ifed.driver.api.http.isFinished
import org.jetbrains.ifed.driver.client.DriverClient
import org.jetbrains.ifed.tool.compile
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertNotNull
import org.testcontainers.junit.jupiter.Testcontainers
import java.util.UUID

@Serializable
data class ServerState(val totalCount: Int) {
  companion object {
    @OptIn(ExperimentalSerializationApi::class)
    fun load(bytes: ByteArray): ServerState = ProtoBuf.decodeFromByteArray(serializer(), bytes)
  }
}

@Testcontainers
@Tag("docker")
class DriverTest : FederatedTestBase() {

  @Test
  fun `interactive task persists client supplied round and completes`() = runTest(timeout = 3.minutes) {
    val code = """
      data class ServerState(val totalCount: Int)
      data class AgentState(val localCount: Int)
      data class InterState(val interCount: Int)
      data class AggrState(val aggCount: Int)
      data class DataRecord(val count: Int)

      fun init(): ServerState = ServerState(0)
      fun prepare(serverState: ServerState) = (AgentState(0) to InterState(serverState.totalCount))
      fun federate(state: AgentState, data: Sequence<DataRecord>) = AgentState(state.localCount + data.sumOf { it.count })
      fun aggregate(agentStates: Sequence<AgentState>) = AggrState(agentStates.map { it.localCount }.sum())
      fun finalize(aggrState: AggrState, interState: InterState) = ServerState(aggrState.aggCount + interState.interCount)
    """

    val plan = compile(code, tempDir.toFile())
    val client = DriverClient("http://localhost:${driver.port()}")
    val taskId = "interactive-${UUID.randomUUID()}"
    val task = readTaskSpec("input/task-kotlin.json").let {
      val response = client.getUploads(listOf("plan.pb"))
      val uploadStorage = createArtifactStorage(response.storage)
      val upload = response.uploads["plan.pb"]!!
      val ref = uploadStorage.upload(plan, upload.uploadUri).copy(path = upload.path)
      it.copy(
        computation = it.computation.copy(serverPlan = ref, agentPlan = ref),
        iterationCount = null,
        interactive = true,
        roundInputTimeoutSeconds = 60,
        taskId = taskId,
      )
    }
    val input = RoundInputRequest(iteration = 1, path = "", checksum = "", useInit = true)

    val created = client.createTask(task)
    assertEquals(taskId, created.taskId)

    client.submitRound(taskId, input)
    client.submitRound(taskId, input)

    var round = client.getRound(taskId, 1)
    var polls = 0
    while (!round.ready) {
      check(polls++ < 90) { "Interactive round did not finalize within ${polls * 200}ms" }
      delay(200)
      round = client.getRound(taskId, 1)
    }
    assertNotNull(round.storage)
    assertNotNull(round.targetState)

    // Replay after finalization is acknowledged from the persisted manifest rather than failing.
    client.submitRound(taskId, input)
    val replay = client.getRound(taskId, 1)
    assertTrue(replay.ready)
    assertEquals(round.targetState, replay.targetState)

    var status = client.completeTask(taskId)
    polls = 0
    while (!status.isFinished()) {
      check(polls++ < 90) { "Interactive task did not complete within ${polls * 200}ms" }
      delay(200)
      status = client.getTaskStatus(taskId)
    }
    assertEquals(TaskState.SUCCEEDED, status.state)
    assertNotNull(status.result)
  }

  @Test
  fun testEndToEnd() = runTest(timeout = 3.minutes) {
    val code = """
      data class ServerState(val totalCount: Int)
      data class AgentState(val localCount: Int)
      data class InterState(val interCount: Int)
      data class AggrState(val aggCount: Int)
      data class DataRecord(val count: Int)

      fun init(): ServerState = ServerState(0)
      fun prepare(serverState: ServerState) = (AgentState(0) to InterState(interCount = serverState.totalCount))
      fun federate(state: AgentState, data: Sequence<DataRecord>) = AgentState(state.localCount + data.sumOf { it.count })
      fun aggregate(agentStates: Sequence<AgentState>) = AggrState(agentStates.map { it.localCount }.sum())
      fun finalize(aggrState: AggrState, interState: InterState) = ServerState(aggrState.aggCount + interState.interCount)
    """

    val plan = compile(code, tempDir.toFile())
    val client = DriverClient("http://localhost:${driver.port()}")
    val task = readTaskSpec("input/task-kotlin.json").let {
      val response = client.getUploads(listOf("plan.pb"))
      val uploadStorage = createArtifactStorage(response.storage)
      val upload = response.uploads["plan.pb"]!!
      val ref = uploadStorage.upload(plan, upload.uploadUri).copy(path = upload.path)
      it.copy(
        computation = it.computation.copy(serverPlan = ref, agentPlan = ref)
      )
    }

    var status = client.createTask(task)
    while (!status.isFinished()) {
      delay(200)
      status = client.getTaskStatus(status.taskId)
    }

    assertEquals(null, status.error)
    assertNotNull(status.result)

    // A healthy task surfaces no agent errors (folded from the former DriverAbortTest).
    val errors = status.errors
    assertTrue(errors == null || errors.totalReports == 0) { "Expected no errors for healthy task but got: $errors" }

    val resultStorage = createArtifactStorage(status.result!!.storage)
    val actual = ServerState.load(resultStorage.read(status.result!!.targetState).readBytes())
    assertEquals(2 * ((5 + 3 + 7) + (9 + 10 + 11)), actual.totalCount)
  }

  @Test
  fun `abortTask cancels a running task and sets cancelled=true`() = runTest(timeout = 3.minutes) {
    val code = """
      data class ServerState(val count: Int)
      data class AgentState(val n: Int)
      data class InterState(val n: Int)
      data class AggrState(val n: Int)
      data class DataRecord(val count: Int)

      fun init(): ServerState = ServerState(0)
      fun prepare(serverState: ServerState) = (AgentState(0) to InterState(serverState.count))
      fun federate(state: AgentState, data: Sequence<DataRecord>) = AgentState(state.n + data.sumOf { it.count })
      fun aggregate(agentStates: Sequence<AgentState>) = AggrState(agentStates.map { it.n }.sum())
      fun finalize(aggrState: AggrState, interState: InterState) = ServerState(aggrState.n + interState.n)
    """

    val plan = compile(code, tempDir.toFile())
    val client = DriverClient("http://localhost:${driver.port()}")
    // Use many iterations so the task keeps running past the first one.
    val task = readTaskSpec("input/task-kotlin.json").let {
      val response = client.getUploads(listOf("plan.pb"))
      val uploadStorage = createArtifactStorage(response.storage)
      val upload = response.uploads["plan.pb"]!!
      val ref = uploadStorage.upload(plan, upload.uploadUri).copy(path = upload.path)
      it.copy(
        computation = it.computation.copy(serverPlan = ref, agentPlan = ref),
        iterationCount = 100L,
      )
    }

    var status = client.createTask(task)
    val taskId = status.taskId

    // Bound each poll loop: 60 × 200ms = 12s worst case, well under the 3-min test cap.
    val maxPolls = 60
    val pollIntervalMs = 200L

    // Poll until RUNNING (progress non-null), with a bounded guard.
    var runningPolls = 0
    while (status.progress == null && !status.isFinished()) {
      check(runningPolls++ < maxPolls) { "Task did not reach RUNNING within $maxPolls polls" }
      delay(pollIntervalMs)
      status = client.getTaskStatus(taskId)
    }
    assertFalse(status.isFinished(), "Task must still be running before abort")

    // Issue graceful cancel.
    status = client.abortTask(taskId, force = false)

    // Poll until cancelled, with a bounded guard.
    var cancelPolls = 0
    while (!status.cancelled) {
      check(cancelPolls++ < maxPolls) { "Task did not reach cancelled within $maxPolls polls after abort" }
      delay(pollIntervalMs)
      status = client.getTaskStatus(taskId)
    }

    assertTrue(status.cancelled, "cancelled must be true after abort")
    assertNull(status.result, "result must be null for a cancelled task")
    assertTrue(status.isFinished(), "isFinished() must be true when cancelled")
  }

  @Test
  fun `task status reports progress during execution`() = runTest(timeout = 3.minutes) {
    val code = """
      data class ServerState(val totalCount: Int)
      data class AgentState(val localCount: Int)
      data class InterState(val interCount: Int)
      data class AggrState(val aggCount: Int)
      data class DataRecord(val count: Int)

      fun init(): ServerState = ServerState(0)
      fun prepare(serverState: ServerState) = (AgentState(0) to InterState(interCount = serverState.totalCount))
      fun federate(state: AgentState, data: Sequence<DataRecord>) = AgentState(state.localCount + data.sumOf { it.count })
      fun aggregate(agentStates: Sequence<AgentState>) = AggrState(agentStates.map { it.localCount }.sum())
      fun finalize(aggrState: AggrState, interState: InterState) = ServerState(aggrState.aggCount + interState.interCount)
    """

    val plan = compile(code, tempDir.toFile())
    val client = DriverClient("http://localhost:${driver.port()}")
    val task = readTaskSpec("input/task-kotlin.json").let {
      val response = client.getUploads(listOf("plan.pb"))
      val uploadStorage = createArtifactStorage(response.storage)
      val upload = response.uploads["plan.pb"]!!
      val ref = uploadStorage.upload(plan, upload.uploadUri).copy(path = upload.path)
      it.copy(
        computation = it.computation.copy(serverPlan = ref, agentPlan = ref)
      )
    }

    var status = client.createTask(task)
    val validPhases = IterationPhase.entries.toSet()
    val progressSnapshots = mutableListOf<TaskProgress>()

    while (!status.isFinished()) {
      delay(200)
      status = client.getTaskStatus(status.taskId)
      val progress = status.progress
      if (progress != null) {
        progressSnapshots.add(progress)
      }
    }

    assertEquals(null, status.error)
    assertNotNull(status.result)

    assertTrue(progressSnapshots.isNotEmpty(), "Expected at least one status poll to return non-null progress")

    progressSnapshots.forEach { p ->
      p.totalIterations?.let {
        assertTrue(it >= 0, "totalIterations must be non-negative, got $it")
      }
      assertTrue(p.currentIteration >= 0, "currentIteration must be non-negative, got ${p.currentIteration}")
      p.percentage?.let {
        assertTrue(it in 0..100, "percentage must be between 0 and 100, got $it")
      }
      assertTrue(p.submissionsExpected >= 0, "submissionsExpected must be non-negative, got ${p.submissionsExpected}")
      assertTrue(p.submissionsReceived >= 0, "submissionsReceived must be non-negative, got ${p.submissionsReceived}")
    }

    assertTrue(
      progressSnapshots.any { it.totalIterations?.let { total -> total > 0 } == true },
      "At least one snapshot should have totalIterations > 0"
    )
  }

}
