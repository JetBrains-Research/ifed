package org.jetbrains.ifed.engine.kotlin.server

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.ExperimentalSerializationApi
import org.jetbrains.ifed.dataset.api.DatasetIdentity
import org.jetbrains.ifed.dataset.api.DatasetReader
import org.jetbrains.ifed.dataset.api.DatasetRecord
import org.jetbrains.ifed.dataset.api.DatasetStorageView
import org.jetbrains.ifed.engine.api.agent.FederateContext
import org.jetbrains.ifed.engine.api.server.AggregateEngineContext
import org.jetbrains.ifed.engine.api.server.FinalizeEngineContext
import org.jetbrains.ifed.engine.api.server.PrepareEngineContext
import org.jetbrains.ifed.engine.kotlin.agent.KotlinAgentEngine
import org.jetbrains.ifed.engine.kotlin.common.ServerState
import org.jetbrains.ifed.tool.compile
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

private class MapDatasetStorageView(
  private val datasets: Map<String, Sequence<DatasetRecord>>
) : DatasetStorageView {
  override fun openToRead(id: DatasetIdentity): DatasetReader {
    val data = datasets[id.name] ?: throw IllegalArgumentException("Dataset '${id.name}' not found")
    return object : DatasetReader {
      override suspend fun count() = data.count().toLong()
      override suspend fun iterate() = data
      override fun close() {}
    }
  }
}

class FullEngineTest {
  @TempDir
  lateinit var tempDir: File

  @OptIn(ExperimentalSerializationApi::class)
  @Test
  fun `end to end test with all phases`() = runBlocking {
    val code = """
      data class ServerState(val globalWeights: List<Double>, val round: Int)
      data class AgentState(val weights: List<Double>, val bias: Double)
      data class IntermediateState(val momentum: List<Double>)
      data class AggregatedState(val sumWeights: List<Double>, val count: Int)
      data class DataRecord(val x: Double, val y: Double)

      fun prepare(serverState: ServerState): Pair<AgentState, IntermediateState> {
        val agentState = AgentState(serverState.globalWeights, 0.0)
        val intermediateState = IntermediateState(serverState.globalWeights.map { it * 0.1 })
        return agentState to intermediateState
      }

      fun federate(state: AgentState, data: Sequence<DataRecord>): AgentState {
        val updates = data.map { it.x * it.y }.toList()
        val newWeights = state.weights.mapIndexed { i, w -> w + updates.getOrElse(i) { 0.0 } }
        val newBias = state.bias + updates.sum()
        return AgentState(newWeights, newBias)
      }

      fun aggregate(states: Sequence<AgentState>): AggregatedState {
        val allStates = states.toList()
        val count = allStates.size
        val sumWeights = if (count > 0) {
          allStates.first().weights.indices.map { i ->
            allStates.sumOf { it.weights[i] }
          }
        } else {
          emptyList()
        }
        return AggregatedState(sumWeights, count)
      }

      fun finalize(aggregatedState: AggregatedState, intermediateState: IntermediateState): ServerState {
        val avgWeights = if (aggregatedState.count > 0) {
          aggregatedState.sumWeights.map { it / aggregatedState.count }
        } else {
          emptyList()
        }
        val newWeights = avgWeights.zip(intermediateState.momentum).map { (w, m) -> w + m }
        return ServerState(newWeights, 1)
      }
    """

    val planPath = compile(code, tempDir)
    val serverEngine = KotlinServerEngine()
    val agentStatePath = tempDir.resolve("agent.state").toPath()
    val interStatePath = tempDir.resolve("inter.state").toPath()
    val prepareCtx = PrepareEngineContext(
      planPath = planPath.toString(),
      serverStatePath = ServerState(globalWeights = listOf(10.0, 20.0, 30.0), round = 0).save(tempDir).toString(),
      agentStatePath = agentStatePath.toString(),
      interStatePath = interStatePath.toString(),
      metricsPath = tempDir.toPath().resolve("prepare.metrics.json").toString(),
    )

    serverEngine.prepare(prepareCtx)
    val agentStatePaths = listOf(
      sequenceOf(DatasetRecord(mapOf("x" to 1.0, "y" to 2.0)), DatasetRecord(mapOf("x" to 3.0, "y" to 4.0))),
      sequenceOf(DatasetRecord(mapOf("x" to 2.0, "y" to 3.0)), DatasetRecord(mapOf("x" to 4.0, "y" to 5.0))),
      sequenceOf(DatasetRecord(mapOf("x" to 1.5, "y" to 2.5)), DatasetRecord(mapOf("x" to 3.5, "y" to 4.5)))
    ).mapIndexed { i, dataset ->
      val agentEngine = KotlinAgentEngine(MapDatasetStorageView(mapOf("Data" to dataset)))
      val ctx = FederateContext(
        plan = planPath.toString(),
        input = agentStatePath.toString(),
        output = tempDir.resolve("agent-trained-$i.state").toPath().toString(),
        datasets = mapOf("Data" to listOf("v1")),
      )

      agentEngine.federate(ctx)
      ctx.output
    }

    val aggrStatePath = tempDir.resolve("aggregated.state").toPath()
    val aggregateCtx = AggregateEngineContext(
      planPath = planPath.toString(),
      agentStatePaths = agentStatePaths,
      aggrStatePath = aggrStatePath.toString(),
      metricsPath = tempDir.toPath().resolve("aggregate.metrics.json").toString(),
    )
    serverEngine.aggregate(aggregateCtx)

    val serverStatePath = tempDir.resolve("server-final.state").toPath()
    val finalizeCtx = FinalizeEngineContext(
      planPath = planPath.toString(),
      aggrStatePath = aggrStatePath.toString(),
      interStatePath = interStatePath.toString(),
      serverStatePath = serverStatePath.toString(),
      metricsPath = tempDir.toPath().resolve("finalize.metrics.json").toString(),
    )

    serverEngine.finalize(finalizeCtx)
    val finalServerState = ServerState.load(serverStatePath)
    assertEquals(1, finalServerState.round)
    assertEquals(3, finalServerState.globalWeights.size)
  }
}
