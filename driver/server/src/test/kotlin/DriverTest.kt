import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.protobuf.ProtoBuf
import org.jetbrains.ifed.artifactStorage.factory.createArtifactStorage
import org.jetbrains.ifed.driver.api.http.isFinished
import org.jetbrains.ifed.driver.client.DriverClient
import org.jetbrains.ifed.tool.compile
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertNotNull
import org.testcontainers.junit.jupiter.Testcontainers

@Serializable
data class ServerState(val totalCount: Int) {
  companion object {
    @OptIn(ExperimentalSerializationApi::class)
    fun load(bytes: ByteArray): ServerState = ProtoBuf.decodeFromByteArray(serializer(), bytes)
  }
}

@Testcontainers
class DriverTest : FederatedTestBase() {

  @Test
  fun testEndToEnd() = runTest {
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

    val resultStorage = createArtifactStorage(status.result!!.storage)
    val actual = ServerState.load(resultStorage.read(status.result!!.targetState).readBytes())
    assertEquals(2 * ((5 + 3 + 7) + (9 + 10 + 11)), actual.totalCount)
  }
}
