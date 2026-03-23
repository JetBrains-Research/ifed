import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import org.jetbrains.ifed.artifactStorage.api.ArtifactGroupReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorage
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.artifactStorage.factory.createArtifactStorage
import org.jetbrains.ifed.common.serialize.toProto
import org.jetbrains.ifed.engine.api.common.ComputationEngine
import org.jetbrains.ifed.engine.api.common.ExecutionEngineType
import org.jetbrains.ifed.engine.factory.inproc.server.InprocServerEngineConfig
import org.jetbrains.ifed.engine.factory.inproc.server.InprocServerEngineFactory
import org.jetbrains.ifed.executor.api.AggregationArgs
import org.jetbrains.ifed.executor.api.FinalizationArgs
import org.jetbrains.ifed.executor.api.PreparationArgs
import org.jetbrains.ifed.executor.core.ExecutionActivityImpl
import org.jetbrains.ifed.tool.compile
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.measureTime

@Serializable
data class PerfServerState(val weights: List<Double>, val bias: Double, val iteration: Int) {
  companion object
}

@Serializable
data class PerfAgentState(val gradients: List<Double>, val sampleCount: Int) {
  companion object
}

@Serializable
data class PerfInterState(val prevWeights: List<Double>, val prevBias: Double) {
  companion object
}

@Serializable
data class PerfAggrState(val sumGradients: List<Double>, val totalSamples: Int) {
  companion object
}

@Tag("performance")
class ServerPerformanceTest {

  @TempDir
  lateinit var tmpDir: Path

  lateinit var storageSpec: ArtifactStorageSpec.Fs
  lateinit var storage: ArtifactStorage
  lateinit var planRef: ArtifactReference

  private fun activity() = ExecutionActivityImpl(InprocServerEngineFactory(InprocServerEngineConfig()), tmpDir)

  private val engine = ComputationEngine(type = ExecutionEngineType.KOTLIN)

  private val planCode = """
    data class ServerState(val weights: List<Double>, val bias: Double, val iteration: Int)
    data class AgentState(val gradients: List<Double>, val sampleCount: Int)
    data class InterState(val prevWeights: List<Double>, val prevBias: Double)
    data class AggrState(val sumGradients: List<Double>, val totalSamples: Int)

    fun init(): ServerState = ServerState(List(100) { 0.0 }, 0.0, 0)

    fun prepare(state: ServerState) = AgentState(state.weights, 0) to InterState(state.weights, state.bias)

    fun aggregate(states: Sequence<AgentState>): AggrState {
        val list = states.toList()
        val n = list.first().gradients.size
        val sumGrads = DoubleArray(n)
        var totalSamples = 0
        for (s in list) {
            for (i in 0 until n) sumGrads[i] += s.gradients[i]
            totalSamples += s.sampleCount
        }
        return AggrState(sumGrads.toList(), totalSamples)
    }

    fun finalize(aggrState: AggrState, interState: InterState): ServerState {
        val lr = 0.01
        val n = interState.prevWeights.size
        val newWeights = List(n) { i -> interState.prevWeights[i] - lr * aggrState.sumGradients[i] / aggrState.totalSamples }
        return ServerState(newWeights, interState.prevBias, 1)
    }
  """

  @BeforeEach
  fun setUp() = runBlocking {
    storageSpec = ArtifactStorageSpec.Fs(rootDir = tmpDir)
    storage = createArtifactStorage(storageSpec)
    val compiledJar = compile(planCode, tmpDir.toFile())
    planRef = storage.write("plan.jar", compiledJar.toFile().inputStream())
  }

  private fun printTimingStats(label: String, durations: List<Duration>) {
    val sorted = durations.sorted()
    val avg = durations.map { it.inWholeNanoseconds }.average().nanoseconds
    val min = sorted.first()
    val max = sorted.last()
    val p50 = sorted[sorted.size / 2]
    val p95 = sorted[(sorted.size * 0.95).toInt().coerceAtMost(sorted.size - 1)]

    println("=== $label ===")
    println("  Iterations: ${durations.size}")
    println("  Min:  $min")
    println("  Max:  $max")
    println("  Avg:  $avg")
    println("  P50:  $p50")
    println("  P95:  $p95")
    println()
  }

  private fun makeServerState(weightCount: Int): PerfServerState {
    return PerfServerState(
      weights = List(weightCount) { it * 0.01 },
      bias = 0.5,
      iteration = 0
    )
  }

  private fun makeAgentState(weightCount: Int, agentIndex: Int): PerfAgentState {
    return PerfAgentState(
      gradients = List(weightCount) { (it + agentIndex) * 0.001 },
      sampleCount = 100 + agentIndex
    )
  }

  @Test
  fun testPreparePerformance() = runTest {
    val activity = activity()
    val warmupIterations = 3
    val measuredIterations = 10

    for ((label, weightCount) in listOf("small" to 10, "medium" to 100, "large" to 1_000)) {
      val serverState = makeServerState(weightCount)
      val serverStateRef = storage.write(
        "server_state_$label.bin",
        serverState.toProto().toByteArray().inputStream()
      )

      // Warmup
      repeat(warmupIterations) { i ->
        val args = PreparationArgs(
          taskId = "perf-prepare-$label",
          storage = storageSpec,
          engine = engine,
          plan = planRef,
          serverState = serverStateRef,
          interState = "inter_warmup_${label}_$i.bin",
          agentState = "agent_warmup_${label}_$i.bin",
        )
        activity.prepare(args)
      }

      // Measured
      val durations = (0 until measuredIterations).map { i ->
        val args = PreparationArgs(
          taskId = "perf-prepare-$label",
          storage = storageSpec,
          engine = engine,
          plan = planRef,
          serverState = serverStateRef,
          interState = "inter_measured_${label}_$i.bin",
          agentState = "agent_measured_${label}_$i.bin",
        )
        measureTime { activity.prepare(args) }
      }

      printTimingStats("Prepare ($label, weights=$weightCount)", durations)
    }
  }

  @Test
  fun testAggregatePerformance() = runTest {
    val activity = activity()
    val warmupIterations = 3
    val measuredIterations = 10
    val weightCount = 100

    for (agentCount in listOf(5, 20, 50)) {
      val agentStateRefs = (0 until agentCount).map { idx ->
        val agentState = makeAgentState(weightCount, idx)
        storage.write(
          "agent_state_${agentCount}_$idx.bin",
          agentState.toProto().toByteArray().inputStream()
        )
      }

      // Warmup
      repeat(warmupIterations) { i ->
        val args = AggregationArgs(
          taskId = "perf-aggr-$agentCount",
          iterationNumber = 0,
          plan = planRef,
          agentStates = ArtifactGroupReference(dir = "", refs = agentStateRefs),
          aggrState = "aggr_warmup_${agentCount}_$i.bin",
          engine = engine,
          storage = storageSpec,
        )
        activity.aggregate(args)
      }

      // Measured
      val durations = (0 until measuredIterations).map { i ->
        val args = AggregationArgs(
          taskId = "perf-aggr-$agentCount",
          iterationNumber = 0,
          plan = planRef,
          agentStates = ArtifactGroupReference(dir = "", refs = agentStateRefs),
          aggrState = "aggr_measured_${agentCount}_$i.bin",
          engine = engine,
          storage = storageSpec,
        )
        measureTime { activity.aggregate(args) }
      }

      printTimingStats("Aggregate (agents=$agentCount, weights=$weightCount)", durations)
    }
  }

  @Test
  fun testFinalizePerformance() = runTest {
    val activity = activity()
    val warmupIterations = 3
    val measuredIterations = 10
    val weightCount = 100

    val aggrState = PerfAggrState(
      sumGradients = List(weightCount) { it * 0.05 },
      totalSamples = 500
    )
    val interState = PerfInterState(
      prevWeights = List(weightCount) { it * 0.01 },
      prevBias = 0.5
    )
    val aggrRef = storage.write("finalize_aggr.bin", aggrState.toProto().toByteArray().inputStream())
    val interRef = storage.write("finalize_inter.bin", interState.toProto().toByteArray().inputStream())

    // Warmup
    repeat(warmupIterations) { i ->
      val args = FinalizationArgs(
        taskId = "perf-finalize",
        storage = storageSpec,
        engine = engine,
        plan = planRef,
        aggrState = aggrRef,
        interState = interRef,
        serverState = "server_warmup_$i.bin",
      )
      activity.finalize(args)
    }

    // Measured
    val durations = (0 until measuredIterations).map { i ->
      val args = FinalizationArgs(
        taskId = "perf-finalize",
        storage = storageSpec,
        engine = engine,
        plan = planRef,
        aggrState = aggrRef,
        interState = interRef,
        serverState = "server_measured_$i.bin",
      )
      measureTime { activity.finalize(args) }
    }

    printTimingStats("Finalize (weights=$weightCount)", durations)
  }

  @Test
  fun testFullIterationCyclePerformance() = runTest {
    val activity = activity()
    val warmupIterations = 2
    val measuredIterations = 5
    val weightCount = 100
    val agentCount = 10

    // Pre-create server state and agent state artifacts
    val serverStateRef = storage.write(
      "cycle_server.bin",
      makeServerState(weightCount).toProto().toByteArray().inputStream()
    )
    val agentStateRefs = (0 until agentCount).map { idx ->
      storage.write(
        "cycle_agent_$idx.bin",
        makeAgentState(weightCount, idx).toProto().toByteArray().inputStream()
      )
    }

    fun runCycle(tag: String, iteration: Int) {
      // Prepare
      val prepResult = activity.prepare(PreparationArgs(
        taskId = "perf-cycle",
        storage = storageSpec,
        engine = engine,
        plan = planRef,
        serverState = serverStateRef,
        interState = "cycle_inter_${tag}_$iteration.bin",
        agentState = "cycle_agent_${tag}_$iteration.bin",
      ))

      // Aggregate
      val aggrResult = activity.aggregate(AggregationArgs(
        taskId = "perf-cycle",
        iterationNumber = 0,
        plan = planRef,
        agentStates = ArtifactGroupReference(dir = "", refs = agentStateRefs),
        aggrState = "cycle_aggr_${tag}_$iteration.bin",
        engine = engine,
        storage = storageSpec,
      ))

      // Finalize
      activity.finalize(FinalizationArgs(
        taskId = "perf-cycle",
        storage = storageSpec,
        engine = engine,
        plan = planRef,
        aggrState = aggrResult.aggrState,
        interState = prepResult.interState,
        serverState = "cycle_final_server_${tag}_$iteration.bin",
      ))
    }

    // Warmup
    repeat(warmupIterations) { i -> runCycle("warmup", i) }

    // Measured
    val durations = (0 until measuredIterations).map { i ->
      measureTime { runCycle("measured", i) }
    }

    printTimingStats("Full Iteration Cycle (agents=$agentCount, weights=$weightCount)", durations)
  }
}
