package org.jetbrains.ifed.engine.factory.sandbox.server

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.engine.api.common.ExecutionEngineType
import org.jetbrains.ifed.engine.api.server.AggregateEngineContext
import org.jetbrains.ifed.engine.api.server.FinalizeEngineContext
import org.jetbrains.ifed.engine.api.server.InitEngineContext
import org.jetbrains.ifed.engine.api.server.NoopTaskEnvironmentFactory
import org.jetbrains.ifed.engine.api.server.PrepareEngineContext
import org.jetbrains.ifed.engine.api.server.ServerEngine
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
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteRecursively
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTime

@Tag("performance")
@TestInstance(Lifecycle.PER_CLASS)
class SandboxServerPerformanceTest {

  private lateinit var factory: SandboxServerEngineFactory
  private lateinit var engine: ServerEngine
  private lateinit var planPath: Path
  private lateinit var classLevelTempDir: Path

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

  @BeforeAll
  fun setUp() {
    classLevelTempDir = Files.createTempDirectory("sandbox-server-perf-")
    val config = SandboxServerEngineConfig(
      pool = WorkerPoolConfig(
        workerCount = 2,
        idleTimeout = Duration.ofSeconds(5)
      ),
      isolation = IsolationConfig(
        memoryLimitMb = 512,
        cpuLimit = 1,
      ),
      envFactory = NoopTaskEnvironmentFactory,
    )

    factory = SandboxServerEngineFactory(config)
    runBlocking { factory.start() }
    engine = factory.create(ExecutionEngineType.KOTLIN)
    planPath = compile(planCode, classLevelTempDir.toFile())
  }

  @OptIn(ExperimentalPathApi::class)
  @AfterAll
  fun tearDown() {
    factory.close()
    if (::classLevelTempDir.isInitialized) classLevelTempDir.deleteRecursively()
  }

  private val warmupIterations = 5
  private val measuredIterations = 10

  private fun printTimingStats(label: String, durations: List<kotlin.time.Duration>) {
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

  /**
   * Produces a valid server state file by calling engine.init, which serializes the state
   * using the plan's own data classes and the engine's internal protobuf serialization.
   */
  private suspend fun produceServerState(dir: Path, name: String): Path {
    val serverStatePath = dir.resolve(name)
    engine.init(InitEngineContext(
      planPath = planPath.toString(),
      serverStatePath = serverStatePath.toString(),
      agentPlanPath = planPath.toString(),
    ))
    return serverStatePath
  }

  /**
   * Produces valid agent state, inter state files by calling engine.prepare.
   * Returns (agentStatePath, interStatePath).
   */
  private suspend fun producePrepareOutputs(
    dir: Path,
    serverStatePath: Path,
    prefix: String,
  ): Pair<Path, Path> {
    val agentStatePath = dir.resolve("${prefix}_agent.bin")
    val interStatePath = dir.resolve("${prefix}_inter.bin")
    engine.prepare(PrepareEngineContext(
      planPath = planPath.toString(),
      serverStatePath = serverStatePath.toString(),
      agentStatePath = agentStatePath.toString(),
      interStatePath = interStatePath.toString(),
      metricsPath = dir.resolve("${prefix}_prepare.metrics.json").toString(),
    ))
    return agentStatePath to interStatePath
  }

  /**
   * Produces a valid aggr state file by calling engine.aggregate.
   */
  private suspend fun produceAggrState(
    dir: Path,
    agentStatePaths: List<Path>,
    name: String,
  ): Path {
    val aggrStatePath = dir.resolve(name)
    engine.aggregate(AggregateEngineContext(
      planPath = planPath.toString(),
      agentStatePaths = agentStatePaths.map { it.toString() },
      aggrStatePath = aggrStatePath.toString(),
      metricsPath = dir.resolve("${name}_aggregate.metrics.json").toString(),
    ))
    return aggrStatePath
  }

  @Test
  fun testInitPerformance(@TempDir tempDir: Path) = runTest(timeout = 60.seconds) {
    // Warmup
    repeat(warmupIterations) { i ->
      val path = tempDir.resolve("warmup_init_$i.bin")
      engine.init(InitEngineContext(
        planPath = planPath.toString(),
        serverStatePath = path.toString(),
        agentPlanPath = planPath.toString(),
      ))
    }

    // Measured
    val durations = (0 until measuredIterations).map { i ->
      val path = tempDir.resolve("measured_init_$i.bin")
      measureTime {
        engine.init(InitEngineContext(
          planPath = planPath.toString(),
          serverStatePath = path.toString(),
          agentPlanPath = planPath.toString(),
        ))
      }
    }

    printTimingStats("Init (sandbox overhead)", durations)
  }

  @Test
  fun testPreparePerformance(@TempDir tempDir: Path) = runTest(timeout = 60.seconds) {
    val setupDir = tempDir.resolve("setup").createDirectories()

    for ((label, weightCount) in listOf("small" to 10, "large" to 1_000)) {
      // Produce a server state with the desired weight count using a custom plan
      val customPlanCode = """
        data class ServerState(val weights: List<Double>, val bias: Double, val iteration: Int)
        data class AgentState(val gradients: List<Double>, val sampleCount: Int)
        data class InterState(val prevWeights: List<Double>, val prevBias: Double)
        data class AggrState(val sumGradients: List<Double>, val totalSamples: Int)

        fun init(): ServerState = ServerState(List($weightCount) { it * 0.01 }, 0.5, 0)
        fun prepare(state: ServerState) = AgentState(state.weights, 0) to InterState(state.weights, state.bias)
        fun aggregate(states: Sequence<AgentState>): AggrState {
            val list = states.toList()
            val n = list.first().gradients.size
            val sumGrads = DoubleArray(n)
            var totalSamples = 0
            for (s in list) { for (i in 0 until n) sumGrads[i] += s.gradients[i]; totalSamples += s.sampleCount }
            return AggrState(sumGrads.toList(), totalSamples)
        }
        fun finalize(aggrState: AggrState, interState: InterState): ServerState {
            val lr = 0.01
            val n = interState.prevWeights.size
            val newWeights = List(n) { i -> interState.prevWeights[i] - lr * aggrState.sumGradients[i] / aggrState.totalSamples }
            return ServerState(newWeights, interState.prevBias, 1)
        }
      """
      val customPlanPath = compile(customPlanCode, setupDir.toFile())

      // Produce initial server state via init
      val serverStatePath = setupDir.resolve("server_state_$label.bin")
      engine.init(InitEngineContext(
        planPath = customPlanPath.toString(),
        serverStatePath = serverStatePath.toString(),
        agentPlanPath = customPlanPath.toString(),
      ))

      // Warmup
      repeat(warmupIterations) { i ->
        engine.prepare(PrepareEngineContext(
          planPath = customPlanPath.toString(),
          serverStatePath = serverStatePath.toString(),
          agentStatePath = tempDir.resolve("warmup_agent_${label}_$i.bin").toString(),
          interStatePath = tempDir.resolve("warmup_inter_${label}_$i.bin").toString(),
          metricsPath = tempDir.resolve("warmup_prepare_${label}_$i.metrics.json").toString(),
        ))
      }

      // Measured
      val durations = (0 until measuredIterations).map { i ->
        measureTime {
          engine.prepare(PrepareEngineContext(
            planPath = customPlanPath.toString(),
            serverStatePath = serverStatePath.toString(),
            agentStatePath = tempDir.resolve("measured_agent_${label}_$i.bin").toString(),
            interStatePath = tempDir.resolve("measured_inter_${label}_$i.bin").toString(),
            metricsPath = tempDir.resolve("measured_prepare_${label}_$i.metrics.json").toString(),
          ))
        }
      }

      printTimingStats("Prepare ($label, weights=$weightCount)", durations)
    }
  }

  @Test
  fun testAggregatePerformance(@TempDir tempDir: Path) = runTest(timeout = 60.seconds) {
    val setupDir = tempDir.resolve("setup").createDirectories()

    // Produce server state and agent state via init + prepare
    val serverStatePath = produceServerState(setupDir, "server_state.bin")

    for (agentCount in listOf(5, 20)) {
      // Produce multiple agent state files by running prepare multiple times
      val agentStatePaths = (0 until agentCount).map { idx ->
        val (agentPath, _) = producePrepareOutputs(setupDir, serverStatePath, "agent_setup_$idx")
        agentPath
      }

      // Warmup
      repeat(warmupIterations) { i ->
        engine.aggregate(AggregateEngineContext(
          planPath = planPath.toString(),
          agentStatePaths = agentStatePaths.map { it.toString() },
          aggrStatePath = tempDir.resolve("warmup_aggr_${agentCount}_$i.bin").toString(),
          metricsPath = tempDir.resolve("warmup_aggregate_${agentCount}_$i.metrics.json").toString(),
        ))
      }

      // Measured
      val durations = (0 until measuredIterations).map { i ->
        measureTime {
          engine.aggregate(AggregateEngineContext(
            planPath = planPath.toString(),
            agentStatePaths = agentStatePaths.map { it.toString() },
            aggrStatePath = tempDir.resolve("measured_aggr_${agentCount}_$i.bin").toString(),
            metricsPath = tempDir.resolve("measured_aggregate_${agentCount}_$i.metrics.json").toString(),
          ))
        }
      }

      printTimingStats("Aggregate (agents=$agentCount, weights=100)", durations)
    }
  }

  @Test
  fun testFinalizePerformance(@TempDir tempDir: Path) = runTest(timeout = 60.seconds) {
    val setupDir = tempDir.resolve("setup").createDirectories()

    // Produce server state, then prepare outputs, then aggregate output
    val serverStatePath = produceServerState(setupDir, "server_state.bin")
    val (agentStatePath, interStatePath) = producePrepareOutputs(setupDir, serverStatePath, "finalize_setup")
    val aggrStatePath = produceAggrState(setupDir, listOf(agentStatePath), "aggr_state.bin")

    // Warmup
    repeat(warmupIterations) { i ->
      engine.finalize(FinalizeEngineContext(
        planPath = planPath.toString(),
        aggrStatePath = aggrStatePath.toString(),
        interStatePath = interStatePath.toString(),
        serverStatePath = tempDir.resolve("warmup_final_$i.bin").toString(),
        metricsPath = tempDir.resolve("warmup_finalize_$i.metrics.json").toString(),
      ))
    }

    // Measured
    val durations = (0 until measuredIterations).map { i ->
      measureTime {
        engine.finalize(FinalizeEngineContext(
          planPath = planPath.toString(),
          aggrStatePath = aggrStatePath.toString(),
          interStatePath = interStatePath.toString(),
          serverStatePath = tempDir.resolve("measured_final_$i.bin").toString(),
          metricsPath = tempDir.resolve("measured_finalize_$i.metrics.json").toString(),
        ))
      }
    }

    printTimingStats("Finalize (weights=100)", durations)
  }

  @Test
  fun testFullCyclePerformance(@TempDir tempDir: Path) = runTest(timeout = 60.seconds) {
    val setupDir = tempDir.resolve("setup").createDirectories()
    val agentCount = 5

    // Produce initial server state
    val serverStatePath = produceServerState(setupDir, "server_state.bin")

    // Produce agent states for aggregation (simulating multiple agents)
    val agentStatePaths = (0 until agentCount).map { idx ->
      val (agentPath, _) = producePrepareOutputs(setupDir, serverStatePath, "cycle_setup_$idx")
      agentPath
    }

    // Warmup
    repeat(warmupIterations) { i ->
      val agentOut = tempDir.resolve("warmup_cycle_agent_$i.bin")
      val interOut = tempDir.resolve("warmup_cycle_inter_$i.bin")
      val aggrOut = tempDir.resolve("warmup_cycle_aggr_$i.bin")
      val finalOut = tempDir.resolve("warmup_cycle_final_$i.bin")

      engine.prepare(PrepareEngineContext(
        planPath = planPath.toString(),
        serverStatePath = serverStatePath.toString(),
        agentStatePath = agentOut.toString(),
        interStatePath = interOut.toString(),
        metricsPath = tempDir.resolve("warmup_cycle_prepare_$i.metrics.json").toString(),
      ))
      engine.aggregate(AggregateEngineContext(
        planPath = planPath.toString(),
        agentStatePaths = agentStatePaths.map { it.toString() },
        aggrStatePath = aggrOut.toString(),
        metricsPath = tempDir.resolve("warmup_cycle_aggregate_$i.metrics.json").toString(),
      ))
      engine.finalize(FinalizeEngineContext(
        planPath = planPath.toString(),
        aggrStatePath = aggrOut.toString(),
        interStatePath = interOut.toString(),
        serverStatePath = finalOut.toString(),
        metricsPath = tempDir.resolve("warmup_cycle_finalize_$i.metrics.json").toString(),
      ))
    }

    // Measured
    val durations = (0 until measuredIterations).map { i ->
      val agentOut = tempDir.resolve("measured_cycle_agent_$i.bin")
      val interOut = tempDir.resolve("measured_cycle_inter_$i.bin")
      val aggrOut = tempDir.resolve("measured_cycle_aggr_$i.bin")
      val finalOut = tempDir.resolve("measured_cycle_final_$i.bin")

      measureTime {
        engine.prepare(PrepareEngineContext(
          planPath = planPath.toString(),
          serverStatePath = serverStatePath.toString(),
          agentStatePath = agentOut.toString(),
          interStatePath = interOut.toString(),
          metricsPath = tempDir.resolve("measured_cycle_prepare_$i.metrics.json").toString(),
        ))
        engine.aggregate(AggregateEngineContext(
          planPath = planPath.toString(),
          agentStatePaths = agentStatePaths.map { it.toString() },
          aggrStatePath = aggrOut.toString(),
          metricsPath = tempDir.resolve("measured_cycle_aggregate_$i.metrics.json").toString(),
        ))
        engine.finalize(FinalizeEngineContext(
          planPath = planPath.toString(),
          aggrStatePath = aggrOut.toString(),
          interStatePath = interOut.toString(),
          serverStatePath = finalOut.toString(),
          metricsPath = tempDir.resolve("measured_cycle_finalize_$i.metrics.json").toString(),
        ))
      }
    }

    printTimingStats("Full Cycle (prepare->aggregate->finalize, agents=$agentCount, weights=100)", durations)
  }
}
