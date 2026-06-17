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
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.TestInstance.Lifecycle
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.time.Duration.Companion.seconds

// Integration tests for metrics path wiring through SandboxServerEngineFactory -> ServerEngineProxy ->
// CommandExecutor -> real worker subprocess. The Kotlin engine never writes metrics (Stage 1 = PyTorch only),
// so these tests verify the absent-file-tolerated path across all three phases.
@TestInstance(Lifecycle.PER_CLASS)
class SandboxServerEngineMetricsTest {

    private lateinit var factory: SandboxServerEngineFactory
    private lateinit var engine: ServerEngine
    private lateinit var classLevelTempDir: Path

    // Minimal Kotlin plan supporting all four phases.
    private val planCode = """
        data class ServerState(val v: Int)
        data class AgentState(val v: Int)
        data class InterState(val v: Int)
        data class AggrState(val v: Int)

        fun init(): ServerState = ServerState(0)
        fun prepare(state: ServerState) = AgentState(state.v) to InterState(state.v)
        fun aggregate(states: Sequence<AgentState>): AggrState =
            AggrState(states.map { it.v }.sum())
        fun finalize(aggr: AggrState, inter: InterState): ServerState =
            ServerState(aggr.v + inter.v)
    """

    @BeforeAll
    fun setUp() {
        classLevelTempDir = Files.createTempDirectory("sandbox-metrics-test-")
        val config = SandboxServerEngineConfig(
            pool = WorkerPoolConfig(
                workerCount = 1,
                idleTimeout = Duration.ofSeconds(10),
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
    }

    @OptIn(ExperimentalPathApi::class)
    @AfterAll
    fun tearDown() {
        factory.close()
        if (::classLevelTempDir.isInitialized) classLevelTempDir.deleteRecursively()
    }

    // aggregate through the sandbox does not error and leaves metricsPath absent when engine writes nothing.
    @Test
    fun aggregateMetricsPathAbsentWhenEngineWritesNothing(@TempDir tempDir: Path) = runTest(timeout = 30.seconds) {
        val planPath = compile(planCode, tempDir.toFile())

        // Produce init state.
        val serverStatePath = tempDir.resolve("server.bin")
        engine.init(InitEngineContext(
            planPath = planPath.toString(),
            serverStatePath = serverStatePath.toString(),
            agentPlanPath = planPath.toString(),
        ))

        // Produce agent state via prepare.
        val agentStatePath = tempDir.resolve("agent.bin")
        val interStatePath = tempDir.resolve("inter.bin")
        engine.prepare(PrepareEngineContext(
            planPath = planPath.toString(),
            serverStatePath = serverStatePath.toString(),
            agentStatePath = agentStatePath.toString(),
            interStatePath = interStatePath.toString(),
            metricsPath = tempDir.resolve("prepare.metrics.json").toString(),
        ))

        val aggrStatePath = tempDir.resolve("aggr.bin")
        val aggregateMetricsPath = tempDir.resolve("aggregate.metrics.json")

        // aggregate does not throw; Kotlin engine writes no metrics file.
        engine.aggregate(AggregateEngineContext(
            planPath = planPath.toString(),
            agentStatePaths = listOf(agentStatePath.toString()),
            aggrStatePath = aggrStatePath.toString(),
            metricsPath = aggregateMetricsPath.toString(),
        ))

        assertFalse(aggregateMetricsPath.toFile().exists(), "metrics file must be absent: Kotlin engine does not write it")
        assertNotNull(aggrStatePath.toFile().takeIf { it.exists() }, "aggrState must be written normally")
    }

    // prepare and finalize phases are each tolerated when metricsPath is absent after the call.
    @Test
    fun prepareAndFinalizeMetricsPathsAbsentWhenEngineWritesNothing(@TempDir tempDir: Path) = runTest(timeout = 30.seconds) {
        val planPath = compile(planCode, tempDir.toFile())
        val serverStatePath = tempDir.resolve("server.bin")
        engine.init(InitEngineContext(
            planPath = planPath.toString(),
            serverStatePath = serverStatePath.toString(),
            agentPlanPath = planPath.toString(),
        ))

        val agentStatePath = tempDir.resolve("agent.bin")
        val interStatePath = tempDir.resolve("inter.bin")
        val prepareMetrics = tempDir.resolve("prepare.metrics.json")

        engine.prepare(PrepareEngineContext(
            planPath = planPath.toString(),
            serverStatePath = serverStatePath.toString(),
            agentStatePath = agentStatePath.toString(),
            interStatePath = interStatePath.toString(),
            metricsPath = prepareMetrics.toString(),
        ))

        assertFalse(prepareMetrics.toFile().exists(), "prepare metrics must be absent")

        val aggrStatePath = tempDir.resolve("aggr.bin")
        engine.aggregate(AggregateEngineContext(
            planPath = planPath.toString(),
            agentStatePaths = listOf(agentStatePath.toString()),
            aggrStatePath = aggrStatePath.toString(),
            metricsPath = tempDir.resolve("agg.metrics.json").toString(),
        ))

        val finalServerStatePath = tempDir.resolve("server_final.bin")
        val finalizeMetrics = tempDir.resolve("finalize.metrics.json")

        engine.finalize(FinalizeEngineContext(
            planPath = planPath.toString(),
            aggrStatePath = aggrStatePath.toString(),
            interStatePath = interStatePath.toString(),
            serverStatePath = finalServerStatePath.toString(),
            metricsPath = finalizeMetrics.toString(),
        ))

        assertFalse(finalizeMetrics.toFile().exists(), "finalize metrics must be absent")
        assertNotNull(finalServerStatePath.toFile().takeIf { it.exists() }, "final server state must be written")
    }
}
