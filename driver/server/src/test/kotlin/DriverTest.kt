import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.ExperimentalSerializationApi
import kotlin.time.Duration.Companion.minutes
import kotlinx.serialization.Serializable
import kotlinx.serialization.protobuf.ProtoBuf
import org.jetbrains.ifed.artifactStorage.factory.createArtifactStorage
import org.jetbrains.ifed.driver.api.http.IterationPhase
import org.jetbrains.ifed.driver.api.http.TaskProgress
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
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse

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
      assertTrue(p.totalIterations >= 0, "totalIterations must be non-negative, got ${p.totalIterations}")
      assertTrue(p.currentIteration >= 0, "currentIteration must be non-negative, got ${p.currentIteration}")
      assertTrue(p.percentage in 0..100, "percentage must be between 0 and 100, got ${p.percentage}")
      assertTrue(p.submissionsExpected >= 0, "submissionsExpected must be non-negative, got ${p.submissionsExpected}")
      assertTrue(p.submissionsReceived >= 0, "submissionsReceived must be non-negative, got ${p.submissionsReceived}")
    }

    assertTrue(
      progressSnapshots.any { it.totalIterations > 0 },
      "At least one snapshot should have totalIterations > 0"
    )
  }

  // Confirms temporal_* SDK metrics (WorkerService's Tally scope) reach /metrics via the real Temporal container.
  @Test
  fun `metrics endpoint exposes temporal SDK metrics once the worker is polling`() = runTest(timeout = 1.minutes) {
    val port = driver.port()
    val httpClient = HttpClient.newHttpClient()
    val request = HttpRequest.newBuilder(URI.create("http://localhost:$port/metrics")).GET().build()

    // A temporal_*_seconds_bucket line with a finite le carrying count > 0 proves samples land in real buckets, not +Inf.
    fun hasFiniteTemporalBucketSample(text: String): Boolean =
      text.lineSequence().any { line ->
        line.startsWith("temporal_") && line.contains("_seconds_bucket") &&
          Regex("le=\"([^\"]+)\"").find(line)?.groupValues?.get(1).let { it != null && it != "+Inf" } &&
          ((line.substringAfterLast(' ').trim().toDoubleOrNull()) ?: 0.0) > 0.0
      }

    var body = ""
    val deadlineMs = System.currentTimeMillis() + 45_000
    while (System.currentTimeMillis() < deadlineMs) {
      body = httpClient.send(request, HttpResponse.BodyHandlers.ofString()).body()
      if (body.contains("temporal_") && hasFiniteTemporalBucketSample(body)) break
      // Real-clock pacing: runTest's virtual-time delay() would busy-spin the blocking HTTP loop.
      Thread.sleep(1_000)
    }

    assertTrue(body.contains("temporal_"), "Expected temporal_* SDK metrics once the driver's Temporal worker is polling")
    assertTrue(
      hasFiniteTemporalBucketSample(body),
      "Expected a temporal_*_seconds_bucket with a finite le and count > 0 (guards the histogram units fix)",
    )
  }
}
