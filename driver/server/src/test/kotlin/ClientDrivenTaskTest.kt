import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.protobuf.ProtoBuf
import org.jetbrains.ifed.artifactStorage.factory.createArtifactStorage
import org.jetbrains.ifed.driver.api.http.FederatedIterationSpec
import org.jetbrains.ifed.driver.api.http.FederatedIterationStatus
import org.jetbrains.ifed.driver.api.http.IterationConflictException
import org.jetbrains.ifed.driver.api.http.isFinished
import org.jetbrains.ifed.driver.client.DriverClient
import org.jetbrains.ifed.driver.client.DriverClientException
import org.jetbrains.ifed.tool.compile
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.testcontainers.junit.jupiter.Testcontainers
import java.nio.file.Files
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.minutes

@Serializable
private data class CdServerState(val totalCount: Int)

@Testcontainers
@Tag("docker")
class ClientDrivenTaskTest : FederatedTestBase() {

  // Kotlin plan identical to DriverTest; records finalised aggregate per iteration.
  private val planCode = """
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

  @OptIn(ExperimentalSerializationApi::class)
  private fun encodeState(totalCount: Int): ByteArray =
    ProtoBuf { encodeDefaults = true }.encodeToByteArray(CdServerState.serializer(), CdServerState(totalCount))

  @OptIn(ExperimentalSerializationApi::class)
  private fun decodeState(bytes: ByteArray): CdServerState =
    ProtoBuf { encodeDefaults = true }.decodeFromByteArray(CdServerState.serializer(), bytes)

  // Uploads bytes to GCS via the driver's signed-URL mechanism, returns a signed-path-corrected ref.
  private suspend fun uploadState(client: DriverClient, bytes: ByteArray): org.jetbrains.ifed.artifactStorage.api.ArtifactReference {
    val response = client.getUploads(listOf("state.pb"))
    val uploadStorage = createArtifactStorage(response.storage)
    val upload = response.uploads["state.pb"]!!
    val tmp = Files.createTempFile(tempDir, "state", ".pb")
    tmp.toFile().writeBytes(bytes)
    return uploadStorage.upload(tmp, upload.uploadUri).copy(path = upload.path)
  }

  // Builds and uploads the plan jar; returns a task spec configured with that plan and iterationCount=0.
  private suspend fun prepareClientDrivenTask(client: DriverClient) = run {
    val plan = compile(planCode, tempDir.toFile())
    val response = client.getUploads(listOf("plan.pb"))
    val uploadStorage = createArtifactStorage(response.storage)
    val upload = response.uploads["plan.pb"]!!
    val ref = uploadStorage.upload(plan, upload.uploadUri).copy(path = upload.path)
    val base = readTaskSpec("input/task-kotlin.json")
    base.copy(
      computation = base.computation.copy(serverPlan = ref, agentPlan = ref),
      iterationCount = 0L,
    )
  }

  // runTest's delay() is virtual time, so a poll loop must pace itself off the test dispatcher.
  private suspend fun pause(millis: Long) = withContext(Dispatchers.Default) { delay(millis) }

  // Polls getIteration until isFinished(), retrying 404s while the record is not yet committed.
  private suspend fun pollIterationFinished(
    client: DriverClient,
    taskId: String,
    iterationNumber: Long,
    maxPolls: Int = 150,
  ): FederatedIterationStatus {
    var polls = 0
    while (true) {
      check(polls++ < maxPolls) { "Iteration $iterationNumber did not finish within $maxPolls polls" }
      pause(200)
      val iter = try {
        client.getIteration(taskId, iterationNumber)
      } catch (e: DriverClientException) {
        // 404 can arrive briefly before the workflow task commits the in-flight record.
        if (e.status == HttpStatusCode.NotFound) continue else throw e
      }
      if (iter.isFinished()) return iter
    }
  }

  // Agent-sum for the fixture: (5+3+7) + (9+10+11) = 45 per iteration.
  private val perIterationAggregate = 45

  @Test
  fun `iteration 1 runs a full federate round and result matches managed output`() = runTest(timeout = 3.minutes) {
    val client = DriverClient("http://localhost:${driver.port()}")
    val taskSpec = prepareClientDrivenTask(client)
    var status = client.createTask(taskSpec)
    val taskId = status.taskId

    val initStateRef = uploadState(client, encodeState(0))
    val iterStatus = client.createIteration(taskId, FederatedIterationSpec(afterIteration = 0L, sourceState = initStateRef))
    assertEquals(1L, iterStatus.iterationNumber)
    assertNull(iterStatus.error)

    val finished = pollIterationFinished(client, taskId, 1L)
    assertNull(finished.error)
    assertNotNull(finished.targetState)
    assertEquals(initStateRef.checksum, finished.sourceChecksum, "the accepted spec's checksum must be echoed back")

    val resultStorage = createArtifactStorage(finished.storage)
    val actual = decodeState(resultStorage.read(finished.targetState!!).readBytes())
    // One iteration over the two-agent fixture: finalize(aggregate(15+30), interState(0)) = 45.
    assertEquals(perIterationAggregate, actual.totalCount)

    // Also verify getTaskStatus surfaces the latest iteration.
    status = client.getTaskStatus(taskId)
    assertNull(status.error)
    assertNull(status.result, "client-driven task must not be marked finished just because an iteration completed")
    val latestIter = status.iteration
    assertNotNull(latestIter)
    assertEquals(1L, latestIter!!.iterationNumber)
    assertNotNull(latestIter.targetState)
  }

  @Test
  fun `iteration 2 continues from iteration 1 with no sourceState`() = runTest(timeout = 3.minutes) {
    val client = DriverClient("http://localhost:${driver.port()}")
    val taskId = client.createTask(prepareClientDrivenTask(client)).taskId

    val seed = uploadState(client, encodeState(0))
    client.createIteration(taskId, FederatedIterationSpec(afterIteration = 0L, sourceState = seed))
    val iter1 = pollIterationFinished(client, taskId, 1L)
    assertNull(iter1.error)
    // The value the client is handed is signed, so it could never be a sourceState; it omits it instead.
    assertTrue(iter1.targetState!!.path.startsWith("/")) { "expected a signed locator, got '${iter1.targetState!!.path}'" }

    client.createIteration(taskId, FederatedIterationSpec(afterIteration = 1L))
    val iter2 = pollIterationFinished(client, taskId, 2L)
    assertNull(iter2.error)
    assertEquals(
      iter1.targetState!!.checksum, iter2.sourceChecksum,
      "iteration 2 must have run from exactly the state iteration 1 produced",
    )

    val actual = decodeState(createArtifactStorage(iter2.storage).read(iter2.targetState!!).readBytes())
    // 45 + 45 proves the server resolved its own record, not a re-seeded or stale state.
    assertEquals(perIterationAggregate * 2, actual.totalCount)
  }

  @Test
  fun `the signed targetState is not a valid sourceState`() = runTest(timeout = 3.minutes) {
    val client = DriverClient("http://localhost:${driver.port()}")
    val taskId = client.createTask(prepareClientDrivenTask(client)).taskId
    client.createIteration(taskId, FederatedIterationSpec(afterIteration = 0L, sourceState = uploadState(client, encodeState(0))))
    val iter1 = pollIterationFinished(client, taskId, 1L)

    // This is the whole reason `sourceState` is omitted to continue: a sourceState must be a
    // driver-relative path, and what the client is handed for downloading is a signed locator.
    val e = assertFailsWith<DriverClientException> {
      client.createIteration(taskId, FederatedIterationSpec(afterIteration = 1L, sourceState = iter1.targetState!!))
    }
    assertEquals(HttpStatusCode.BadRequest, e.status)
  }

  @Test
  fun `omitting sourceState on the first iteration is rejected`() = runTest(timeout = 3.minutes) {
    val client = DriverClient("http://localhost:${driver.port()}")
    val taskId = client.createTask(prepareClientDrivenTask(client)).taskId

    val e = assertFailsWith<DriverClientException> {
      client.createIteration(taskId, FederatedIterationSpec(afterIteration = 0L))
    }
    assertEquals(HttpStatusCode.BadRequest, e.status, "nothing has run yet, so there is no state to continue from")
  }

  @Test
  fun `iteration 2 with client-modified state proves client owns the state chain`() = runTest(timeout = 3.minutes) {
    val client = DriverClient("http://localhost:${driver.port()}")
    val taskSpec = prepareClientDrivenTask(client)
    val taskId = client.createTask(taskSpec).taskId

    // Iteration 1 from ServerState(0) → expected ServerState(45).
    val ref0 = uploadState(client, encodeState(0))
    client.createIteration(taskId, FederatedIterationSpec(afterIteration = 0L, sourceState = ref0))
    val iter1 = pollIterationFinished(client, taskId, 1L)
    assertNull(iter1.error)

    // Client modifies: instead of passing iter1.targetState unchanged, bump totalCount to 100.
    val modifiedState = uploadState(client, encodeState(100))
    client.createIteration(taskId, FederatedIterationSpec(afterIteration = 1L, sourceState = modifiedState))
    val iter2 = pollIterationFinished(client, taskId, 2L)
    assertNull(iter2.error)
    assertNotNull(iter2.targetState)
    assertEquals(modifiedState.checksum, iter2.sourceChecksum, "iteration 2 must echo the client-modified state's checksum")

    val resultStorage = createArtifactStorage(iter2.storage)
    val actual = decodeState(resultStorage.read(iter2.targetState!!).readBytes())
    // Iteration 2 starts from totalCount=100: finalize(aggregate(45), interState(100)) = 145.
    assertEquals(perIterationAggregate + 100, actual.totalCount)
  }

  @Test
  fun `idempotent replay after iteration 1 returns existing result without running again`() = runTest(timeout = 3.minutes) {
    val client = DriverClient("http://localhost:${driver.port()}")
    val taskSpec = prepareClientDrivenTask(client)
    val taskId = client.createTask(taskSpec).taskId

    val ref0 = uploadState(client, encodeState(0))
    val spec = FederatedIterationSpec(afterIteration = 0L, sourceState = ref0)
    client.createIteration(taskId, spec)
    pollIterationFinished(client, taskId, 1L)

    // Repeat the same create; server must return the existing record.
    val replay = client.createIteration(taskId, spec)
    assertEquals(1L, replay.iterationNumber)
    // The replay response is a finished record (not in-flight).
    assertTrue(replay.isFinished(), "Replay must return the finished iteration 1 record")

    // Confirm no new iteration was spawned.
    val list = client.listIterations(taskId, 1L, 10)
    assertEquals(1, list.size, "Expected exactly one iteration after idempotent replay")
  }

  @Test
  fun `409 when afterIteration is ahead of the server`() = runTest(timeout = 3.minutes) {
    val client = DriverClient("http://localhost:${driver.port()}")
    val taskSpec = prepareClientDrivenTask(client)
    val taskId = client.createTask(taskSpec).taskId

    val ref = uploadState(client, encodeState(0))
    assertFailsWith<IterationConflictException> {
      client.createIteration(taskId, FederatedIterationSpec(afterIteration = 5L, sourceState = ref))
    }
  }

  @Test
  fun `409 when a second create arrives while an iteration is in flight`() = runTest(timeout = 3.minutes) {
    val client = DriverClient("http://localhost:${driver.port()}")
    val taskSpec = prepareClientDrivenTask(client)
    val taskId = client.createTask(taskSpec).taskId

    val ref = uploadState(client, encodeState(0))
    // First create starts iteration 1.
    val first = client.createIteration(taskId, FederatedIterationSpec(afterIteration = 0L, sourceState = ref))
    assertEquals(1L, first.iterationNumber)

    // Second create with afterIteration=1 before iteration 1 completes is ahead of server.
    val ref2 = uploadState(client, encodeState(0))
    assertFailsWith<IterationConflictException> {
      client.createIteration(taskId, FederatedIterationSpec(afterIteration = 1L, sourceState = ref2))
    }

    // Clean up: let the in-flight iteration finish before the test tears down.
    pollIterationFinished(client, taskId, 1L)
  }

  @Test
  fun `listIterations returns both iterations in order, getIteration agrees`() = runTest(timeout = 3.minutes) {
    val client = DriverClient("http://localhost:${driver.port()}")
    val taskSpec = prepareClientDrivenTask(client)
    val taskId = client.createTask(taskSpec).taskId

    val ref0 = uploadState(client, encodeState(0))
    client.createIteration(taskId, FederatedIterationSpec(afterIteration = 0L, sourceState = ref0))
    pollIterationFinished(client, taskId, 1L)

    val ref1 = uploadState(client, encodeState(0))
    client.createIteration(taskId, FederatedIterationSpec(afterIteration = 1L, sourceState = ref1))
    pollIterationFinished(client, taskId, 2L)

    val list = client.listIterations(taskId, 1L, 10)
    assertEquals(2, list.size)
    assertEquals(1L, list[0].iterationNumber)
    assertEquals(2L, list[1].iterationNumber)
    // History carries no state reference, so paging it signs nothing; fetch state via getIteration.
    assertTrue(list.all { it.targetState == null }) { "the listing must not carry state references" }
    assertNull(list[0].error)

    val get1 = client.getIteration(taskId, 1L)
    assertEquals(1L, get1.iterationNumber)
    assertNotNull(get1.targetState)

    val get2 = client.getIteration(taskId, 2L)
    assertEquals(2L, get2.iterationNumber)
    assertNotNull(get2.targetState)
  }

  @Test
  fun `getIteration on a non-existent number returns 404`() = runTest(timeout = 3.minutes) {
    val client = DriverClient("http://localhost:${driver.port()}")
    val taskSpec = prepareClientDrivenTask(client)
    val taskId = client.createTask(taskSpec).taskId

    val ex = assertFailsWith<DriverClientException> {
      client.getIteration(taskId, 99L)
    }
    assertEquals(HttpStatusCode.NotFound, ex.status)
  }

  @Test
  fun `per-iteration cardinality override completes with one contribution from two-agent fixture`() = runTest(timeout = 3.minutes) {
    val client = DriverClient("http://localhost:${driver.port()}")
    val taskSpec = prepareClientDrivenTask(client)
    val taskId = client.createTask(taskSpec).taskId

    val ref = uploadState(client, encodeState(0))
    // cardinality=1 means the iteration waits for only one agent.
    val iterStatus = client.createIteration(
      taskId,
      FederatedIterationSpec(afterIteration = 0L, sourceState = ref, cardinality = 1),
    )
    assertEquals(1L, iterStatus.iterationNumber)

    val finished = pollIterationFinished(client, taskId, 1L)
    assertNull(finished.error)
    assertNotNull(finished.targetState)

    // With cardinality=1 only one agent contributes; result is one agent's sum (either 15 or 30).
    val resultStorage = createArtifactStorage(finished.storage)
    val actual = decodeState(resultStorage.read(finished.targetState!!).readBytes())
    assertTrue(actual.totalCount in setOf(15, 30)) {
      "Expected one-agent aggregate (15 or 30) but got ${actual.totalCount}"
    }
  }

  @Test
  fun `per-iteration cancel leaves task running and next iteration succeeds`() = runTest(timeout = 3.minutes) {
    val client = DriverClient("http://localhost:${driver.port()}")
    val taskSpec = prepareClientDrivenTask(client)
    val taskId = client.createTask(taskSpec).taskId

    // Start an iteration with cardinality 3 — exceeds the two-agent fixture, so it parks waiting.
    val ref = uploadState(client, encodeState(0))
    val started = client.createIteration(
      taskId,
      FederatedIterationSpec(afterIteration = 0L, sourceState = ref, cardinality = 3),
    )
    assertEquals(1L, started.iterationNumber)

    // Poll until iteration 1's record exists, i.e. the child has been started.
    var maxWait = 50
    while (maxWait-- > 0) {
      pause(200)
      val started1 = try {
        client.getIteration(taskId, 1L)
        true
      } catch (e: DriverClientException) {
        if (e.status == HttpStatusCode.NotFound) false else throw e
      }
      if (started1) break
    }

    // Cancel iteration 1.
    client.cancelIteration(taskId, 1L)

    // Poll until iteration 1 reaches a finished state.
    val cancelled = pollIterationFinished(client, taskId, 1L)
    assertEquals("cancelled by client", cancelled.error)
    assertNull(cancelled.targetState)

    // The task itself must still be running (not finished, not cancelled).
    val taskStatus = client.getTaskStatus(taskId)
    assertNull(taskStatus.error)
    assertNull(taskStatus.result)
    assertTrue(!taskStatus.cancelled, "Task must still be running after a single-iteration cancel")

    // Run iteration 2 successfully with normal cardinality.
    val ref2 = uploadState(client, encodeState(0))
    client.createIteration(taskId, FederatedIterationSpec(afterIteration = 1L, sourceState = ref2))
    val iter2 = pollIterationFinished(client, taskId, 2L)
    assertNull(iter2.error)
    assertNotNull(iter2.targetState)
  }

  @Test
  fun `listIterations still returns history after abortTask closes the workflow`() = runTest(timeout = 3.minutes) {
    val client = DriverClient("http://localhost:${driver.port()}")
    val taskSpec = prepareClientDrivenTask(client)
    val taskId = client.createTask(taskSpec).taskId

    // Run one iteration so there is history to query.
    val ref = uploadState(client, encodeState(0))
    client.createIteration(taskId, FederatedIterationSpec(afterIteration = 0L, sourceState = ref))
    pollIterationFinished(client, taskId, 1L)

    // Abort the session.
    val aborted = client.abortTask(taskId, force = false)
    // Poll until the workflow is actually closed.
    var polls = 0
    var abortStatus = aborted
    while (!abortStatus.cancelled) {
      check(polls++ < 60) { "Task did not reach cancelled state within 60 polls" }
      pause(200)
      abortStatus = client.getTaskStatus(taskId)
    }
    assertTrue(abortStatus.cancelled)

    // History query against a closed workflow must succeed (proves the closed-workflow query path).
    val history = client.listIterations(taskId, 1L, 10)
    assertEquals(1, history.size)
    assertEquals(1L, history[0].iterationNumber)
    assertNull(history[0].error)
    // The listing carries no reference, so completeness is asserted where the reference lives.
    assertTrue(client.getIteration(taskId, 1L).isFinished())
  }
}
