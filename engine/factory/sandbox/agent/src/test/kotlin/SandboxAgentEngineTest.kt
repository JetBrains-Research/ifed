package org.jetbrains.ifed.engine.factory.sandbox.agent

import kotlinx.coroutines.*
import kotlinx.coroutines.channels.ClosedReceiveChannelException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.ExperimentalSerializationApi
import org.jetbrains.ifed.dataset.api.DatasetIdentity
import org.jetbrains.ifed.dataset.api.DatasetMetadata
import org.jetbrains.ifed.dataset.api.DatasetRecord
import org.jetbrains.ifed.dataset.api.RetentionPolicy
import org.jetbrains.ifed.dataset.chronicleQueue.ChronicleQueueDatasetStorage
import org.jetbrains.ifed.dataset.chronicleQueue.ChronicleQueueDatasetStorageContext
import org.jetbrains.ifed.engine.api.agent.AgentEngine
import org.jetbrains.ifed.engine.api.agent.FederateContext
import org.jetbrains.ifed.engine.api.common.ExecutionEngineType
import org.jetbrains.ifed.engine.kotlin.common.AgentState
import org.jetbrains.ifed.engine.sandbox.isolation.api.IsolationConfig
import org.jetbrains.ifed.engine.sandbox.pool.WorkerPoolConfig
import org.jetbrains.ifed.tool.compile
import org.junit.jupiter.api.*
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalSerializationApi::class)
class SandboxAgentEngineTest {
  companion object {
    lateinit var datasetDir: Path

    val DATA_META = DatasetIdentity(
      name = "data",
      version = "1"
    )

    @BeforeAll
    @JvmStatic
    fun setUpDatasets() = runBlocking {
      datasetDir = Files.createTempDirectory("ifed-test-datasets-")
      val storage = ChronicleQueueDatasetStorage(ChronicleQueueDatasetStorageContext(datasetDir))
      storage.openToWrite(DatasetMetadata(DATA_META, RetentionPolicy(), emptyMap())).use { writer ->
        writer.write(DatasetRecord(mapOf("x" to 1.0, "y" to 2.0)))
        writer.write(DatasetRecord(mapOf("x" to 3.0, "y" to 4.0)))
      }
    }

    @AfterAll
    @JvmStatic
    @OptIn(ExperimentalPathApi::class)
    fun cleanUpDatasets() {
      if (::datasetDir.isInitialized) datasetDir.deleteRecursively()
    }
  }

  lateinit var factory: SandboxAgentEngineFactory
  lateinit var engine: AgentEngine

  @BeforeEach
  fun setUp() {
    val config = SandboxAgentEngineConfig(
      datasetDir = datasetDir.toString(),
      pool = WorkerPoolConfig(
        workerCount = 2,
        idleTimeout = Duration.ofMillis(500)
      ),
      isolation = IsolationConfig(
        memoryLimitMb = 512,
        cpuLimit = 1,
        readablePaths = listOf(datasetDir),
      ),
    )

    factory = SandboxAgentEngineFactory(config)
    runBlocking { factory.start() }
    engine = factory.create(ExecutionEngineType.KOTLIN)
  }

  @AfterEach
  fun tearDown() {
    factory.close()
  }

  private fun federateCode(body: String) = """
    data class ModelState(val weights: List<Double>, val bias: Double)
    data class DataRecord(val x: Double, val y: Double)
    fun federate(state: ModelState, data: Sequence<DataRecord>): ModelState {
      $body
    }
  """

  private suspend fun runFederate(planCode: String, init: AgentState, tempDir: Path, tag: String = ""): AgentState {
    val planPath = compile(planCode, tempDir.toFile())
    val inputPath = init.save(tempDir.toFile(), "input$tag.state")
    val outputPath = tempDir.resolve("output$tag.state")
    engine.federate(
      FederateContext(
        plan = planPath.toString(),
        input = inputPath.toString(),
        output = outputPath.toString(),
        datasetVersions = mapOf("data" to listOf(DATA_META.version)),
      )
    )
    return AgentState.load(outputPath)
  }

  @Test
  fun startsWorkerProcessAndExecutesFederate(@TempDir tempDir: Path) = runTest(timeout = 30.seconds) {
    val code = federateCode("val count = data.count(); return ModelState(state.weights, state.bias + count)")
    val result = runFederate(code, AgentState(listOf(1.0, 2.0), 0.0), tempDir)
    assertEquals(listOf(1.0, 2.0), result.weights)
    assertEquals(2.0, result.bias)
  }

  @Test
  fun multipleConcurrentFederateCommands(@TempDir tempDir: Path) = runTest(timeout = 30.seconds) {
    val code1 = federateCode("return ModelState(state.weights, state.bias + 1)")
    val code2 = federateCode("return ModelState(state.weights, state.bias + 2)")
    val init = AgentState(listOf(1.0), 0.0)

    val (result1, result2) = listOf(
      async { runFederate(code1, init, tempDir, "-1") },
      async { runFederate(code2, init, tempDir, "-2") }
    ).awaitAll()

    assertEquals(1.0, result1.bias)
    assertEquals(2.0, result2.bias)
  }

  @Test
  fun workerPoolReusesWorkers(@TempDir tempDir: Path) = runTest(timeout = 30.seconds) {
    val init = AgentState(listOf(1.0), 0.0)
    repeat(3) { index ->
      val code = federateCode("return ModelState(state.weights, ${index}.0)")
      val result = runFederate(code, init, tempDir, "-$index")
      assertEquals(index.toDouble(), result.bias)
    }
  }

  @Test
  fun factoryCloseStopsWorkerProcesses(@TempDir tempDir: Path) = runTest(timeout = 30.seconds) {
    val code = federateCode("return ModelState(state.weights, 100.0)")
    val result = runFederate(code, AgentState(listOf(1.0), 0.0), tempDir)
    assertEquals(100.0, result.bias)

    factory.close()

    assertThrows<ClosedReceiveChannelException> {
      runFederate(code, AgentState(listOf(1.0), 0.0), tempDir, "-after-close")
    }
  }

  @Test
  fun factoryCreateSupportsKotlinEngineType() {
    val kotlinEngine = factory.create(ExecutionEngineType.KOTLIN)
    assertNotNull(kotlinEngine)
  }

  @Test
  fun factoryCreateThrowsForUnknownEngineType() {
    assertThrows<IllegalArgumentException> {
      factory.create(ExecutionEngineType.UNKNOWN)
    }
  }

  @Test
  fun factoryDoubleStartIsIdempotent() = runTest(timeout = 30.seconds) {
    factory.start()
    val tempDir = Files.createTempDirectory("double-start-test")
    try {
      val code = federateCode("return ModelState(state.weights, 999.0)")
      val result = runFederate(code, AgentState(listOf(1.0), 0.0), tempDir)
      assertEquals(999.0, result.bias)
    } finally {
      @OptIn(ExperimentalPathApi::class)
      tempDir.deleteRecursively()
    }
  }

  @Test
  fun idleTimeoutStopsAndRestartsWorker(@TempDir tempDir: Path) = runTest(timeout = 60.seconds) {
    val code = federateCode("return ModelState(state.weights, 42.0)")
    val init = AgentState(listOf(1.0), 0.0)

    val result1 = runFederate(code, init, tempDir, "-before")
    assertEquals(42.0, result1.bias)

    Thread.sleep(2000)

    val result2 = runFederate(code, init, tempDir, "-after")
    assertEquals(42.0, result2.bias)
  }

  @Test
  fun cancelledFederateStopsWorkerAndPoolRecovers(@TempDir tempDir: Path) = runBlocking {
    val slowCode = federateCode("Thread.sleep(60_000); return ModelState(state.weights, state.bias)")
    val planPath = compile(slowCode, tempDir.toFile())
    val init = AgentState(listOf(1.0), 0.0)
    val inputPath = init.save(tempDir.toFile(), "input-slow.state")
    val outputPath = tempDir.resolve("output-slow.state")

    val federateJob = launch {
      engine.federate(
        FederateContext(
          plan = planPath.toString(),
          input = inputPath.toString(),
          output = outputPath.toString(),
          datasetVersions = mapOf("data" to listOf(DATA_META.version)),
        )
      )
    }

    delay(3000)
    val cancelStart = System.currentTimeMillis()
    federateJob.cancel()
    federateJob.join()
    val cancelDuration = System.currentTimeMillis() - cancelStart
    assert(cancelDuration < 10_000) { "Cancellation took ${cancelDuration}ms, expected < 10s" }

    val quickCode = federateCode("return ModelState(state.weights, 42.0)")
    val result = runFederate(quickCode, init, tempDir, "-after-cancel")
    assertEquals(42.0, result.bias)
  }

  @Test
  fun federateUsesDatasetFromStorage(@TempDir tempDir: Path) = runTest(timeout = 30.seconds) {
    val code = federateCode(
      """
      val sum = data.sumOf { it.x + it.y }
      return ModelState(state.weights, sum)
    """
    )
    val result = runFederate(code, AgentState(listOf(1.0), 0.0), tempDir)
    assertEquals(10.0, result.bias)
  }
}
