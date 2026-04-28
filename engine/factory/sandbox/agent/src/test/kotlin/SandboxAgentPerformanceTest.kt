package org.jetbrains.ifed.engine.factory.sandbox.agent

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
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
import kotlin.random.Random
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTime

@Tag("performance")
@TestInstance(Lifecycle.PER_CLASS)
class SandboxAgentPerformanceTest {

  companion object {
    val SMALL = DatasetIdentity("Data", "small")     // 100 records
    val MEDIUM = DatasetIdentity("Data", "medium")    // 5_000 records
    val LARGE = DatasetIdentity("Data", "large")      // 50_000 records
    val WIDE = DatasetIdentity("Data", "wide")          // 10_000 records, 50 fields

    const val WARMUP = 5
    const val MEASURED = 10
  }

  private lateinit var datasetDir: Path
  private lateinit var shareDir: Path
  private lateinit var planDir: Path
  private lateinit var factory: SandboxAgentEngineFactory
  private lateinit var engine: AgentEngine

  private lateinit var simplePlanPath: Path
  private lateinit var complexPlanPath: Path

  @BeforeAll
  fun setUp() = runBlocking {
    datasetDir = Files.createTempDirectory("sandbox-agent-perf-datasets-")
    shareDir = Files.createTempDirectory("sandbox-agent-perf-libs-")
    planDir = Files.createTempDirectory("sandbox-agent-perf-plans-")

    val rng = Random(42)
    val cq = ChronicleQueueDatasetStorage(ChronicleQueueDatasetStorageContext(datasetDir))

    // Small: 100 records, 2 fields
    cq.openToWrite(DatasetMetadata(SMALL, RetentionPolicy(), mapOf("x" to "float64", "y" to "float64"))).use { w ->
      repeat(100) { w.write(DatasetRecord(mapOf("x" to rng.nextDouble(), "y" to rng.nextDouble()))) }
    }

    // Medium: 5_000 records, 2 fields
    cq.openToWrite(DatasetMetadata(MEDIUM, RetentionPolicy(), mapOf("x" to "float64", "y" to "float64"))).use { w ->
      repeat(5_000) { w.write(DatasetRecord(mapOf("x" to rng.nextDouble(), "y" to rng.nextDouble()))) }
    }

    // Large: 50_000 records, 2 fields
    cq.openToWrite(DatasetMetadata(LARGE, RetentionPolicy(), mapOf("x" to "float64", "y" to "float64"))).use { w ->
      repeat(50_000) { w.write(DatasetRecord(mapOf("x" to rng.nextDouble(), "y" to rng.nextDouble()))) }
    }

    // Wide: 10_000 records, features list + label
    cq.openToWrite(DatasetMetadata(WIDE, RetentionPolicy(), mapOf("features" to "list<float64>", "label" to "float64"))).use { w ->
      repeat(10_000) {
        val features = (0 until 50).map { rng.nextDouble() }
        w.write(DatasetRecord(mapOf("features" to features, "label" to rng.nextDouble())))
      }
    }
    cq.close()

    // Start sandbox factory
    val preprocCacheDir = Files.createTempDirectory("ifed-perf-preproc-cache-")
    val config = SandboxAgentEngineConfig(
      datasetDir = datasetDir.toString(),
      dependencyDir = shareDir,
      libraryDir = shareDir,
      pool = WorkerPoolConfig(workerCount = 2, idleTimeout = Duration.ofSeconds(30)),
      isolation = IsolationConfig(
        memoryLimitMb = 512,
        cpuLimit = 1,
        readablePaths = listOf(datasetDir),
        writablePaths = listOf(preprocCacheDir),
      ),
      preprocessCacheDir = preprocCacheDir,
    )
    factory = SandboxAgentEngineFactory(config)
    factory.start()
    engine = factory.create(ExecutionEngineType.KOTLIN)

    // Compile plans
    simplePlanPath = compile("""
      data class ModelState(val weights: List<Double>, val bias: Double)
      data class DataRecord(val x: Double, val y: Double)
      fun federate(state: ModelState, data: Sequence<DataRecord>): ModelState {
          var sumX = 0.0; var sumY = 0.0; var count = 0
          for (s in data) { sumX += s.x; sumY += s.y; count++ }
          return ModelState(state.weights.map { it + sumX / count }, state.bias + sumY / count)
      }
    """, planDir.toFile())

    complexPlanPath = compile("""
      data class ModelState(val weights: List<Double>, val bias: Double)
      data class Sample(val features: List<Double>, val label: Double)
      fun federate(state: ModelState, data: Sequence<Sample>): ModelState {
          val lr = 0.01
          val w = state.weights.toMutableList()
          var b = state.bias
          for (s in data) {
              val pred = s.features.zip(w).sumOf { (f, wi) -> f * wi } + b
              val error = pred - s.label
              for (i in w.indices) w[i] -= lr * error * s.features[i]
              b -= lr * error
          }
          return ModelState(w.toList(), b)
      }
    """, planDir.toFile())
  }

  @OptIn(ExperimentalPathApi::class)
  @AfterAll
  fun tearDown() {
    factory.close()
    if (::datasetDir.isInitialized) datasetDir.deleteRecursively()
    if (::shareDir.isInitialized) shareDir.deleteRecursively()
    if (::planDir.isInitialized) planDir.deleteRecursively()
  }

  private fun reportTimings(label: String, durations: List<kotlin.time.Duration>) {
    val sorted = durations.sorted()
    val avg = sorted.map { it.inWholeNanoseconds }.average() / 1_000_000.0
    val min = sorted.first()
    val max = sorted.last()
    val p50 = sorted[sorted.size / 2]
    val p95 = sorted[(sorted.size * 0.95).toInt().coerceAtMost(sorted.size - 1)]
    println("=== $label ===")
    println("  Iterations: ${durations.size}")
    println("  Min:  $min")
    println("  Max:  $max")
    println("  Avg:  ${"%.2f".format(avg)}ms")
    println("  P50:  $p50")
    println("  P95:  $p95")
    println()
  }

  private suspend fun runFederate(planPath: Path, init: AgentState, tempDir: Path, datasetId: DatasetIdentity, tag: String) {
    val inputPath = init.save(tempDir.toFile(), "in-$tag.state")
    val outputPath = tempDir.resolve("out-$tag.state")
    engine.federate(FederateContext(
      plan = planPath.toString(),
      input = inputPath.toString(),
      output = outputPath.toString(),
      datasets = mapOf(datasetId.name to listOf(datasetId.version)),
    ))
  }

  private suspend fun benchmark(label: String, planPath: Path, init: AgentState, datasetId: DatasetIdentity, tempDir: Path) {
    repeat(WARMUP) { i -> runFederate(planPath, init, tempDir, datasetId, "w$i") }

    val durations = (0 until MEASURED).map { i ->
      measureTime { runFederate(planPath, init, tempDir, datasetId, "m$i") }
    }
    reportTimings(label, durations)
  }

  @Test
  fun testFederateSmallDataset(@TempDir tempDir: Path) = runTest(timeout = 120.seconds) {
    benchmark("Sandbox: SmallDataset(100 records, CQ)", simplePlanPath,
      AgentState(listOf(0.1, 0.2), 0.0), SMALL, tempDir)
  }

  @Test
  fun testFederateMediumDataset(@TempDir tempDir: Path) = runTest(timeout = 120.seconds) {
    benchmark("Sandbox: MediumDataset(5,000 records, CQ)", simplePlanPath,
      AgentState(listOf(0.1, 0.2), 0.0), MEDIUM, tempDir)
  }

  @Test
  fun testFederateLargeDataset(@TempDir tempDir: Path) = runTest(timeout = 120.seconds) {
    benchmark("Sandbox: LargeDataset(50,000 records, CQ)", simplePlanPath,
      AgentState(listOf(0.1, 0.2), 0.0), LARGE, tempDir)
  }

  @Test
  fun testFederateComplexComputation(@TempDir tempDir: Path) = runTest(timeout = 120.seconds) {
    val init = AgentState((0 until 50).map { Random(42).nextDouble(-1.0, 1.0) }, 0.0)
    benchmark("Sandbox: ComplexComputation(10,000 records, 50 features, CQ)", complexPlanPath,
      init, WIDE, tempDir)
  }

  @Test
  fun testConcurrentFederate(@TempDir tempDir: Path) = runTest(timeout = 120.seconds) {
    val init = AgentState(listOf(0.1, 0.2), 0.0)

    repeat(WARMUP) { i -> runFederate(simplePlanPath, init, tempDir, MEDIUM, "cw$i") }

    val durations = (0 until MEASURED).map { i ->
      measureTime {
        listOf(
          async { runFederate(simplePlanPath, init, tempDir, MEDIUM, "ca$i") },
          async { runFederate(simplePlanPath, init, tempDir, MEDIUM, "cb$i") },
        ).awaitAll()
      }
    }
    reportTimings("Sandbox: ConcurrentFederate(2 workers, 5,000 records, CQ)", durations)
  }
}
