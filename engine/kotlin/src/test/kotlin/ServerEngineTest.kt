package org.jetbrains.ifed.engine.kotlin

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.io.bytestring.ByteString
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.protobuf.ProtoBuf
import org.jetbrains.ifed.engine.api.FinalizeEngineContext
import org.jetbrains.ifed.engine.api.InitEngineContext
import org.jetbrains.ifed.engine.api.PrepareEngineContext
import org.jetbrains.ifed.tool.compile
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

class ServerEngineTest {
  @TempDir
  lateinit var tempDir: File

  val engine = KotlinServerEngine()

  @OptIn(ExperimentalSerializationApi::class)
  @Test
  fun `init creates initial server state`() = runBlocking {
    val code = """
      data class ServerState(val globalWeights: List<Double>, val round: Int)
      fun init(): ServerState = ServerState(listOf(0.0, 0.0, 0.0), 0)
    """

    val context = InitEngineContext(
      plan = compile(code, tempDir),
      serverStatePath = tempDir.resolve("server.ckpt").toPath(),
    )

    engine.init(context)
    val serverState = ServerState.load(context.serverStatePath)
    assertEquals(listOf(0.0, 0.0, 0.0), serverState.globalWeights)
    assertEquals(0, serverState.round)
  }

  @OptIn(ExperimentalSerializationApi::class)
  @Test
  fun `prepare creates agent and intermediate state from server state`() = runBlocking {
    val code = """
      data class ServerState(val globalWeights: List<Double>, val round: Int)
      data class AgentState(val weights: List<Double>, val bias: Double)
      data class IntermediateState(val momentum: List<Double>)
      fun prepare(serverState: ServerState): Pair<AgentState, IntermediateState> {
        val agentState = AgentState(serverState.globalWeights, 32.0)
        val intermediateState = IntermediateState(serverState.globalWeights.map { it * 0.1 })
        return agentState to intermediateState
      }
    """

    val context = PrepareEngineContext(
      plan = compile(code, tempDir),
      serverStatePath = ServerState(globalWeights = listOf(1.0, 2.0, 3.0), round = 0).save(tempDir),
      agentStatePath = tempDir.resolve("agent.ckpt").toPath(),
      interStatePath = tempDir.resolve("inter.ckpt").toPath(),
    )

    engine.prepare(context)
    val agentState = AgentState.load(context.agentStatePath)
    val interState = IntermediateState.load(context.interStatePath)
    assertEquals(listOf(1.0, 2.0, 3.0), agentState.weights)
    assertEquals(0.1, interState.momentum[0], 0.0001)
    assertEquals(0.2, interState.momentum[1], 0.0001)
    assertEquals(0.3, interState.momentum[2], 0.0001)
  }

  @OptIn(ExperimentalSerializationApi::class)
  @Test
  fun `aggregate combines multiple agent checkpoints`() = runBlocking {
    val code = """
      data class AgentState(val weights: List<Double>)
      data class AggregatedState(val sumWeights: List<Double>, val count: Int)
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
    """

    val channel = Channel<ByteString>(capacity = Channel.UNLIMITED).apply {
      send(AgentState(weights = listOf(1.0, 2.0, 3.0), bias = 0.0).toBytes())
      send(AgentState(weights = listOf(4.0, 5.0, 6.0), bias = 0.0).toBytes())
      send(AgentState(weights = listOf(7.0, 8.0, 9.0), bias = 0.0).toBytes())
      close()
    }

    val engine = KotlinServerEngine()
    val resultBytes = engine.aggregate(compile(code, tempDir), channel)
    val aggregatedState = AggregatedState.fromBytes(resultBytes)
    assertEquals(listOf(12.0, 15.0, 18.0), aggregatedState.sumWeights)
    assertEquals(3, aggregatedState.count)
  }

  @OptIn(ExperimentalSerializationApi::class)
  @Test
  fun `aggregate handles empty checkpoints`() = runBlocking {
    val code = """
      data class AgentState(val weights: List<Double>)
      data class AggregatedState(val sumWeights: List<Double>, val count: Int)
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
    """

    val channel = Channel<ByteString>(capacity = Channel.UNLIMITED).apply { close() }
    val engine = KotlinServerEngine()
    val resultBytes = engine.aggregate(compile(code, tempDir), channel)
    val aggregatedState = ProtoBuf.decodeFromByteArray(AggregatedState.serializer(), resultBytes.toByteArray())
    assertEquals(emptyList(), aggregatedState.sumWeights)
    assertEquals(0, aggregatedState.count)
  }

  @OptIn(ExperimentalSerializationApi::class)
  @Test
  fun `finalize combines aggregated and intermediate states`() = runBlocking {
    val code = """
      data class ServerState(val globalWeights: List<Double>, val round: Int)
      data class AggregatedState(val sumWeights: List<Double>, val count: Int)
      data class IntermediateState(val momentum: List<Double>)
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

    val context = FinalizeEngineContext(
      plan = compile(code, tempDir),
      aggrStatePath = AggregatedState(sumWeights = listOf(12.0, 15.0, 18.0), count = 3).save(tempDir),
      interStatePath = IntermediateState(momentum = listOf(0.1, 0.2, 0.3)).save(tempDir),
      serverStatePath = tempDir.resolve("server.ckpt").toPath(),
    )

    engine.finalize(context)
    val serverState = ServerState.load(context.serverStatePath)
    assertEquals(listOf(4.1, 5.2, 6.3), serverState.globalWeights)
    assertEquals(1, serverState.round)
  }
}
