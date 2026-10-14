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
import org.junit.jupiter.api.TestInstance.Lifecycle
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalSerializationApi::class)
@TestInstance(Lifecycle.PER_CLASS)
@Tag("sandbox")
class SandboxAgentEngineTest {
  companion object {
    val DATA_META = DatasetIdentity(
      name = "Data",
      version = "1"
    )
  }

  private lateinit var datasetDir: Path
  private lateinit var shareDir: Path
  private lateinit var preprocCacheDir: Path
  private lateinit var factory: SandboxAgentEngineFactory
  private lateinit var engine: AgentEngine

  @BeforeAll
  fun setUp() = runBlocking {
    datasetDir = Files.createTempDirectory("ifed-test-datasets-")
    shareDir = Files.createTempDirectory("ifed-test-native-libs-")
    preprocCacheDir = Files.createTempDirectory("ifed-test-preproc-cache-")
    val storage = ChronicleQueueDatasetStorage(ChronicleQueueDatasetStorageContext(datasetDir))
    storage.openToWrite(DatasetMetadata(DATA_META, RetentionPolicy(), emptyMap())).use { writer ->
      writer.write(DatasetRecord(mapOf("x" to 1.0, "y" to 2.0)))
      writer.write(DatasetRecord(mapOf("x" to 3.0, "y" to 4.0)))
    }

    val config = SandboxAgentEngineConfig(
      datasetDir = datasetDir.toString(),
      dependencyDir = shareDir,
      libraryDir = shareDir,
      pool = WorkerPoolConfig(
        workerCount = 2,
        idleTimeout = Duration.ofSeconds(5)
      ),
      isolation = IsolationConfig(
        memoryLimitMb = 512,
        cpuLimit = 1,
        readablePaths = listOf(datasetDir),
        writablePaths = listOf(preprocCacheDir),
      ),
    )
    factory = SandboxAgentEngineFactory(config)
    factory.start()
    engine = factory.create(ExecutionEngineType.KOTLIN)
  }

  @AfterAll
  @OptIn(ExperimentalPathApi::class)
  fun tearDown() {
    factory.close()
    if (::datasetDir.isInitialized) datasetDir.deleteRecursively()
    if (::shareDir.isInitialized) shareDir.deleteRecursively()
    if (::preprocCacheDir.isInitialized) preprocCacheDir.deleteRecursively()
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
        datasets = mapOf("Data" to listOf(DATA_META.version)),
        taskId = "test-task",
      )
    )
    return AgentState.load(outputPath)
  }

  @Test
  fun startsWorkerProcessAndExecutesFederate(@TempDir tempDir: Path) = runTest(timeout = 60.seconds) {
    val code = federateCode("val count = data.count(); return ModelState(state.weights, state.bias + count)")
    val result = runFederate(code, AgentState(listOf(1.0, 2.0), 0.0), tempDir)
    assertEquals(listOf(1.0, 2.0), result.weights)
    assertEquals(2.0, result.bias)
  }

  @Test
  fun readsMixedRecordsAfterWorkerHardening(@TempDir tempDir: Path) = runTest(timeout = 60.seconds) {
    val identity = DatasetIdentity("MixedData", "1")
    val storage = ChronicleQueueDatasetStorage(ChronicleQueueDatasetStorageContext(datasetDir))
    storage.use {
      it.openToWrite(DatasetMetadata(identity, RetentionPolicy(), emptyMap())).use { writer ->
        writer.write(DatasetRecord(mapOf("text" to "completion", "accepted" to true, "length" to 10L)))
        writer.write(DatasetRecord(mapOf("text" to "suggestion", "accepted" to false, "length" to 20L)))
      }
    }
    val code = """
      data class ModelState(val weights: List<Double>, val bias: Double)
      data class MixedDataRecord(val text: String, val accepted: Boolean, val length: Long)
      fun federate(state: ModelState, data: Sequence<MixedDataRecord>): ModelState {
        val total = data.sumOf { it.text.length + it.length + if (it.accepted) 1 else 0 }
        return ModelState(state.weights, total.toDouble())
      }
    """
    val planPath = compile(code, tempDir.toFile())
    val inputPath = AgentState(listOf(1.0), 0.0).save(tempDir.toFile(), "mixed-input.state")
    val outputPath = tempDir.resolve("mixed-output.state")

    engine.federate(
      FederateContext(
        plan = planPath.toString(),
        input = inputPath.toString(),
        output = outputPath.toString(),
        datasets = mapOf(identity.name to listOf(identity.version)),
        taskId = "mixed-records",
      )
    )

    assertEquals(51.0, AgentState.load(outputPath).bias)
  }

  @Test
  fun multipleConcurrentFederateCommands(@TempDir tempDir: Path) = runTest(timeout = 60.seconds) {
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
  fun workerPoolReusesWorkers(@TempDir tempDir: Path) = runTest(timeout = 60.seconds) {
    val init = AgentState(listOf(1.0), 0.0)
    repeat(3) { index ->
      val code = federateCode("return ModelState(state.weights, ${index}.0)")
      val result = runFederate(code, init, tempDir, "-$index")
      assertEquals(index.toDouble(), result.bias)
    }
  }

  @Test
  fun factoryCloseStopsWorkerProcesses(@TempDir tempDir: Path) = runTest(timeout = 60.seconds) {
    val localConfig = SandboxAgentEngineConfig(
      datasetDir = datasetDir.toString(),
      dependencyDir = shareDir,
      libraryDir = shareDir,
      pool = WorkerPoolConfig(workerCount = 2, idleTimeout = Duration.ofSeconds(5)),
      isolation = IsolationConfig(
        memoryLimitMb = 512,
        cpuLimit = 1,
        readablePaths = listOf(datasetDir),
        writablePaths = listOf(preprocCacheDir),
      ),
    )
    val localFactory = SandboxAgentEngineFactory(localConfig)
    localFactory.start()
    val localEngine = localFactory.create(ExecutionEngineType.KOTLIN)

    val code = federateCode("return ModelState(state.weights, 100.0)")
    val planPath = compile(code, tempDir.toFile())
    val init = AgentState(listOf(1.0), 0.0)
    val inputPath = init.save(tempDir.toFile(), "input.state")
    val outputPath = tempDir.resolve("output.state")
    localEngine.federate(
      FederateContext(
        plan = planPath.toString(),
        input = inputPath.toString(),
        output = outputPath.toString(),
        datasets = mapOf("Data" to listOf(DATA_META.version)),
        taskId = "test-task",
      )
    )
    assertEquals(100.0, AgentState.load(outputPath).bias)

    localFactory.close()

    assertThrows<ClosedReceiveChannelException> {
      val outputPath2 = tempDir.resolve("output-after-close.state")
      localEngine.federate(
        FederateContext(
          plan = planPath.toString(),
          input = inputPath.toString(),
          output = outputPath2.toString(),
          datasets = mapOf("Data" to listOf(DATA_META.version)),
          taskId = "test-task",
        )
      )
    }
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
          datasets = mapOf("Data" to listOf(DATA_META.version)),
          taskId = "test-task",
        )
      )
    }

    delay(2000)
    withTimeout(15_000) {
      federateJob.cancelAndJoin()
    }

    val quickCode = federateCode("return ModelState(state.weights, 42.0)")
    val result = runFederate(quickCode, init, tempDir, "-after-cancel")
    assertEquals(42.0, result.bias)
  }

  @Test
  fun federateUsesDatasetFromStorage(@TempDir tempDir: Path) = runTest(timeout = 60.seconds) {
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
