import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.protobuf.ProtoBuf
import org.jetbrains.ifed.artifactStorage.factory.createArtifactStorage
import org.jetbrains.ifed.driver.api.http.isFinished
import org.jetbrains.ifed.driver.client.DriverClient
import org.jetbrains.ifed.tool.compile
import org.junit.jupiter.api.*
import org.testcontainers.junit.jupiter.Testcontainers
import java.nio.file.Path
import kotlin.time.measureTime
import kotlin.time.Duration as KDuration

@Serializable
data class PerfResult(val totalCount: Int) {
  companion object {
    @OptIn(ExperimentalSerializationApi::class)
    fun load(bytes: ByteArray): PerfResult = ProtoBuf.decodeFromByteArray(serializer(), bytes)
  }
}

@Tag("performance")
@Tag("docker")
@Testcontainers
class PerformanceTest : FederatedTestBase() {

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

  private lateinit var compiledPlan: Path

  @BeforeEach
  fun compilePlan() {
    compiledPlan = compile(planCode, tempDir.toFile())
  }

  private suspend fun runFederatedTask(iterationCount: Long): Pair<KDuration, PerfResult> {
    val client = DriverClient("http://localhost:${driver.port()}")
    val baseTask = readTaskSpec("input/task-kotlin.json")
    val task = baseTask.let {
      val response = client.getUploads(listOf("plan.pb"))
      val uploadStorage = createArtifactStorage(response.storage)
      val upload = response.uploads["plan.pb"]!!
      val ref = uploadStorage.upload(compiledPlan, upload.uploadUri).copy(path = upload.path)
      it.copy(
        computation = it.computation.copy(serverPlan = ref, agentPlan = ref),
        iterationCount = iterationCount
      )
    }

    var status = client.createTask(task)
    val elapsed = measureTime {
      while (!status.isFinished()) {
        delay(200)
        status = client.getTaskStatus(status.taskId)
      }
    }

    Assertions.assertNull(status.error, "Task failed with error: ${status.error}")
    assertNotNull(status.result)

    val resultStorage = createArtifactStorage(status.result!!.storage)
    val result = PerfResult.load(resultStorage.read(status.result!!.targetState).readBytes())

    return elapsed to result
  }

  @Test
  fun testSingleIterationPerformance() = runTest {
    val iterationCount = 1L
    val perAgentSum = (5 + 3 + 7) + (9 + 10 + 11) // 45

    val (elapsed, result) = runFederatedTask(iterationCount)

    Assertions.assertEquals(iterationCount.toInt() * perAgentSum, result.totalCount)

    println()
    println("=== Single Iteration Performance Report ===")
    println("Iterations:     $iterationCount")
    println("Agents:         2")
    println("Total time:     $elapsed")
    println("============================================")
    println()
  }

  @Test
  fun testMultiIterationPerformance() = runTest {
    val iterationCount = 5L
    val perAgentSum = (5 + 3 + 7) + (9 + 10 + 11) // 45

    val (elapsed, result) = runFederatedTask(iterationCount)

    Assertions.assertEquals(iterationCount.toInt() * perAgentSum, result.totalCount)

    val avgPerIteration = elapsed / iterationCount.toInt()

    println()
    println("=== Multi-Iteration Performance Report ===")
    println("Iterations:         $iterationCount")
    println("Agents:             2")
    println("Total time:         $elapsed")
    println("Avg per iteration:  $avgPerIteration")
    println("===========================================")
    println()
  }

  @Test
  fun testScalingWithIterations() = runTest {
    val iterationCounts = listOf(1L, 2L, 5L)
    val perAgentSum = (5 + 3 + 7) + (9 + 10 + 11) // 45

    val results = mutableListOf<Triple<Long, KDuration, PerfResult>>()

    for (count in iterationCounts) {
      val (elapsed, result) = runFederatedTask(count)
      Assertions.assertEquals(count.toInt() * perAgentSum, result.totalCount,
        "Incorrect result for $count iterations")
      results.add(Triple(count, elapsed, result))
    }

    println()
    println("=== Iteration Scaling Performance Report ===")
    println("Agents: 2")
    println("--------------------------------------------")
    println(String.format("%-12s %-18s %-18s", "Iterations", "Total Time", "Avg/Iteration"))
    println("--------------------------------------------")
    for ((count, elapsed, _) in results) {
      val avg = elapsed / count.toInt()
      println(String.format("%-12d %-18s %-18s", count, elapsed, avg))
    }
    println()

    val baseTime = results.first().second
    val maxTime = results.last().second
    val baseCount = results.first().first
    val maxCount = results.last().first
    val scalingFactor = (maxTime / baseTime) / (maxCount.toDouble() / baseCount.toDouble())
    println("Scaling factor (ideal=1.0): %.2f".format(scalingFactor))
    println("  (ratio of time growth to iteration count growth)")
    println("=============================================")
    println()
  }
}
