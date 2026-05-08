package org.jetbrains.ifed.engine.kotlin.agent

import kotlinx.coroutines.runBlocking
import org.jetbrains.ifed.dataset.api.DatasetIdentity
import org.jetbrains.ifed.dataset.api.DatasetMetadata
import org.jetbrains.ifed.dataset.api.DatasetRecord
import org.jetbrains.ifed.dataset.api.RetentionPolicy
import org.jetbrains.ifed.dataset.chronicleQueue.ChronicleQueueDatasetStorage
import org.jetbrains.ifed.dataset.chronicleQueue.ChronicleQueueDatasetStorageContext
import org.jetbrains.ifed.engine.api.agent.FederateContext
import org.jetbrains.ifed.engine.kotlin.common.AgentState
import org.jetbrains.ifed.tool.compile
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.TestInstance.Lifecycle
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.random.Random
import kotlin.time.measureTime

@Tag("performance")
@TestInstance(Lifecycle.PER_CLASS)
class AgentPerformanceTest {

  companion object {
    val SMALL = DatasetIdentity("Data", "small")     // 100 records, 2 fields
    val MEDIUM = DatasetIdentity("Data", "medium")    // 10_000 records, 2 fields
    val LARGE = DatasetIdentity("Data", "large")      // 100_000 records, 2 fields
    val WIDE = DatasetIdentity("Data", "wide")          // 10_000 records, 50 fields
    val MULTI_TRAIN = DatasetIdentity("Training", "v1")  // 5_000 records
    val MULTI_VAL = DatasetIdentity("Validation", "v1")  // 1_000 records

    const val WARMUP = 5
    const val MEASURED = 10
  }

  private lateinit var datasetDir: Path
  private lateinit var planDir: Path
  private lateinit var storage: ChronicleQueueDatasetStorage

  private lateinit var simplePlan: String
  private lateinit var complexPlan: String
  private lateinit var multiDatasetPlan: String

  @BeforeAll
  fun setUp() = runBlocking {
    datasetDir = Files.createTempDirectory("agent-perf-datasets-")
    planDir = Files.createTempDirectory("agent-perf-plans-")
    storage = ChronicleQueueDatasetStorage(ChronicleQueueDatasetStorageContext(datasetDir))

    val rng = Random(42)

    // Small: 100 records
    storage.openToWrite(DatasetMetadata(SMALL, RetentionPolicy(), mapOf("x" to "float64", "y" to "float64"))).use { w ->
      repeat(100) { w.write(DatasetRecord(mapOf("x" to rng.nextDouble(), "y" to rng.nextDouble()))) }
    }

    // Medium: 10_000 records
    storage.openToWrite(DatasetMetadata(MEDIUM, RetentionPolicy(), mapOf("x" to "float64", "y" to "float64"))).use { w ->
      repeat(10_000) { w.write(DatasetRecord(mapOf("x" to rng.nextDouble(), "y" to rng.nextDouble()))) }
    }

    // Large: 100_000 records
    storage.openToWrite(DatasetMetadata(LARGE, RetentionPolicy(), mapOf("x" to "float64", "y" to "float64"))).use { w ->
      repeat(100_000) { w.write(DatasetRecord(mapOf("x" to rng.nextDouble(), "y" to rng.nextDouble()))) }
    }

    // Wide: 10_000 records, features list + label
    storage.openToWrite(DatasetMetadata(WIDE, RetentionPolicy(), mapOf("features" to "list<float64>", "label" to "float64"))).use { w ->
      repeat(10_000) {
        val features = (0 until 50).map { rng.nextDouble() }
        w.write(DatasetRecord(mapOf("features" to features, "label" to rng.nextDouble())))
      }
    }

    // Multi-dataset: training (5000) + validation (1000)
    storage.openToWrite(DatasetMetadata(MULTI_TRAIN, RetentionPolicy(), mapOf("x" to "float64", "y" to "float64"))).use { w ->
      repeat(5_000) { w.write(DatasetRecord(mapOf("x" to rng.nextDouble(), "y" to rng.nextDouble()))) }
    }
    storage.openToWrite(DatasetMetadata(MULTI_VAL, RetentionPolicy(), mapOf("x" to "float64", "y" to "float64"))).use { w ->
      repeat(1_000) { w.write(DatasetRecord(mapOf("x" to rng.nextDouble(), "y" to rng.nextDouble()))) }
    }

    // Compile plans once
    simplePlan = compile("""
      data class ModelState(val weights: List<Double>, val bias: Double)
      data class Sample(val x: Double, val y: Double)
      fun federate(state: ModelState, data: Sequence<Sample>): ModelState {
          var sumX = 0.0; var sumY = 0.0; var count = 0
          for (s in data) { sumX += s.x; sumY += s.y; count++ }
          val newWeights = state.weights.map { it + sumX / count }
          return ModelState(newWeights, state.bias + sumY / count)
      }
    """, planDir.toFile()).toString()

    complexPlan = compile("""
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
    """, planDir.toFile()).toString()

    multiDatasetPlan = compile("""
      data class ModelState(val weights: List<Double>, val bias: Double)
      data class TrainSample(val x: Double, val y: Double)
      data class ValSample(val x: Double, val y: Double)
      fun federate(state: ModelState, training: Sequence<TrainSample>, validation: Sequence<ValSample>): ModelState {
          var sum = 0.0; var count = 0
          for (s in training) { sum += s.x + s.y; count++ }
          for (s in validation) { sum += s.x + s.y; count++ }
          return ModelState(state.weights.map { it + sum / count }, state.bias)
      }
    """, planDir.toFile()).toString()
  }

  @OptIn(ExperimentalPathApi::class)
  @AfterAll
  fun tearDown() {
    storage.close()
    if (::datasetDir.isInitialized) datasetDir.deleteRecursively()
    if (::planDir.isInitialized) planDir.deleteRecursively()
  }

  private fun reportTimings(label: String, durationsMs: List<Double>) {
    val sorted = durationsMs.sorted()
    val min = sorted.first()
    val max = sorted.last()
    val avg = sorted.average()
    val p50 = sorted[sorted.size / 2]
    val p95 = sorted[(sorted.size * 0.95).toInt().coerceAtMost(sorted.size - 1)]
    println("[$label] iterations=${sorted.size}, min=%.2fms, max=%.2fms, avg=%.2fms, p50=%.2fms, p95=%.2fms".format(min, max, avg, p50, p95))
  }

  private fun runBenchmark(
    label: String,
    plan: String,
    init: AgentState,
    datasetVersions: Map<String, List<String>>,
    tempDir: Path,
  ) = runBlocking {
    val engine = KotlinAgentEngine(storage)

    // Warmup
    repeat(WARMUP) { i ->
      val ctx = FederateContext(plan = plan, input = init.save(tempDir.toFile(), "w$i.state").toString(),
        output = tempDir.resolve("wo$i.state").toString(), datasets = datasetVersions)
      engine.federate(ctx)
    }

    // Measure
    val durationsMs = mutableListOf<Double>()
    repeat(MEASURED) { i ->
      val ctx = FederateContext(plan = plan, input = init.save(tempDir.toFile(), "m$i.state").toString(),
        output = tempDir.resolve("mo$i.state").toString(), datasets = datasetVersions)
      val elapsed = measureTime { engine.federate(ctx) }
      durationsMs.add(elapsed.inWholeNanoseconds / 1_000_000.0)
    }

    reportTimings(label, durationsMs)
  }

  @Test
  fun testFederateSmallDataset(@TempDir tempDir: Path) {
    runBenchmark("SmallDataset(100 records, CQ)", simplePlan,
      AgentState(listOf(0.5, 0.5), 0.0), mapOf("Data" to listOf(SMALL.version)), tempDir)
  }

  @Test
  fun testFederateMediumDataset(@TempDir tempDir: Path) {
    runBenchmark("MediumDataset(10,000 records, CQ)", simplePlan,
      AgentState(listOf(0.5, 0.5), 0.0), mapOf("Data" to listOf(MEDIUM.version)), tempDir)
  }

  @Test
  fun testFederateLargeDataset(@TempDir tempDir: Path) {
    runBenchmark("LargeDataset(100,000 records, CQ)", simplePlan,
      AgentState(listOf(0.5, 0.5), 0.0), mapOf("Data" to listOf(LARGE.version)), tempDir)
  }

  @Test
  fun testFederateWithMultipleDatasets(@TempDir tempDir: Path) {
    runBenchmark("MultipleDatasets(5,000+1,000 records, CQ)", multiDatasetPlan,
      AgentState(listOf(0.5, 0.5), 0.0),
      mapOf("Training" to listOf(MULTI_TRAIN.version), "Validation" to listOf(MULTI_VAL.version)), tempDir)
  }

  @Test
  fun testFederateComplexComputation(@TempDir tempDir: Path) {
    val init = AgentState((0 until 50).map { Random(42).nextDouble(-1.0, 1.0) }, 0.0)
    runBenchmark("ComplexComputation(10,000 records, 50 features, CQ)", complexPlan,
      init, mapOf("Data" to listOf(WIDE.version)), tempDir)
  }
}
