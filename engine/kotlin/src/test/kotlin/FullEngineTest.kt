package org.jetbrains.ifed.engine.kotlin

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.io.bytestring.ByteString
import kotlinx.serialization.ExperimentalSerializationApi
import org.jetbrains.ifed.dataset.api.DatasetRecord
import org.jetbrains.ifed.engine.api.FederateContext
import org.jetbrains.ifed.engine.api.FinalizeEngineContext
import org.jetbrains.ifed.engine.api.PrepareEngineContext
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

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

      fun aggregate(checkpoints: Sequence<AgentState>): AggregatedState {
        val allCheckpoints = checkpoints.toList()
        val count = allCheckpoints.size
        val sumWeights = if (count > 0) {
          allCheckpoints.first().weights.indices.map { i ->
            allCheckpoints.sumOf { it.weights[i] }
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

    val plan = compile(code, tempDir)
    val serverEngine = KotlinServerEngine()
    val agentEngine = KotlinAgentEngine()
    val prepareCtx = PrepareEngineContext(
      plan = plan,
      serverCheckpointPath = ServerState(globalWeights = listOf(10.0, 20.0, 30.0), round = 0).save(tempDir),
      outputAgentCheckpointPath = tempDir.resolve("agent.ckpt").toPath(),
      outputIntermediateCheckpointPath = tempDir.resolve("intermediate.ckpt").toPath()
    )

    serverEngine.prepare(prepareCtx)
    val agentState = AgentState.load(prepareCtx.outputAgentCheckpointPath)
    assertEquals(listOf(10.0, 20.0, 30.0), agentState.weights)
    assertEquals(0.0, agentState.bias)

    val agentStates = listOf(
      sequenceOf(DatasetRecord(mapOf("x" to 1.0, "y" to 2.0)), DatasetRecord(mapOf("x" to 3.0, "y" to 4.0))),
      sequenceOf(DatasetRecord(mapOf("x" to 2.0, "y" to 3.0)), DatasetRecord(mapOf("x" to 4.0, "y" to 5.0))),
      sequenceOf(DatasetRecord(mapOf("x" to 1.5, "y" to 2.5)), DatasetRecord(mapOf("x" to 3.5, "y" to 4.5)))
    ).mapIndexed { i, dataset ->
      val ctx = FederateContext(
        plan = plan,
        input = prepareCtx.outputAgentCheckpointPath,
        output = tempDir.resolve("agent-trained-$i.ckpt").toPath(),
        datasets = mapOf("data" to dataset)
      )

      agentEngine.federate(ctx)
      AgentState.load(ctx.output)
    }

    val channel = Channel<ByteString>(capacity = Channel.UNLIMITED).apply {
      agentStates.forEach { send(it.toBytes()) }
      close()
    }

    val aggregatedBytes = serverEngine.aggregate(plan, channel)
    val aggregatedCheckpointPath = tempDir.resolve("aggregated.ckpt")
    aggregatedCheckpointPath.writeBytes(aggregatedBytes.toByteArray())

    val finalizeCtx = FinalizeEngineContext(
      plan = plan,
      aggregatedCheckpointPath = aggregatedCheckpointPath.toPath(),
      intermediateCheckpointPath = prepareCtx.outputIntermediateCheckpointPath,
      outputServerCheckpointPath = tempDir.resolve("server-final.ckpt").toPath()
    )

    serverEngine.finalize(finalizeCtx)
    val finalServerState = ServerState.load(finalizeCtx.outputServerCheckpointPath)
    assertEquals(1, finalServerState.round)
    assertEquals(3, finalServerState.globalWeights.size)
  }
}
