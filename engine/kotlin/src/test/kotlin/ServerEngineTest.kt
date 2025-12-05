package org.jetbrains.ifed.engine.kotlin

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.io.bytestring.ByteString
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.protobuf.ProtoBuf
import org.jetbrains.ifed.engine.api.FinalizeEngineContext
import org.jetbrains.ifed.engine.api.PrepareEngineContext
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

@Serializable
data class ServerState(val globalWeights: List<Double>, val round: Int)

@Serializable
data class AgentState(val weights: List<Double>)

@Serializable
data class IntermediateState(val momentum: List<Double>)

@Serializable
data class AggregatedState(val sumWeights: List<Double>, val count: Int)

class ServerEngineTest {
  @TempDir
  lateinit var tempDir: File

  @OptIn(ExperimentalSerializationApi::class)
  @Test
  fun `prepare creates agent and intermediate state from server state`() = runBlocking {
    val script = """
      import kotlinx.serialization.Serializable

      @Serializable
      data class ServerState(val globalWeights: List<Double>, val round: Int)
      @Serializable
      data class AgentState(val weights: List<Double>)
      @Serializable
      data class IntermediateState(val momentum: List<Double>)

      fun prepare(serverState: ServerState): Pair<AgentState, IntermediateState> {
        val agentState = AgentState(serverState.globalWeights)
        val intermediateState = IntermediateState(serverState.globalWeights.map { it * 0.1 })
        return agentState to intermediateState
      }
    """.trimIndent()

    val serverCheckpointPath = tempDir.resolve("server-${System.nanoTime()}.bin")
    val agentCheckpointPath = tempDir.resolve("agent-${System.nanoTime()}.bin")
    val intermediateCheckpointPath = tempDir.resolve("intermediate-${System.nanoTime()}.bin")

    serverCheckpointPath.createNewFile()
    val initialServerState = ServerState(globalWeights = listOf(1.0, 2.0, 3.0), round = 0)
    serverCheckpointPath.writeBytes(ProtoBuf.encodeToByteArray(ServerState.serializer(), initialServerState))

    val context = PrepareEngineContext(
      plan = compile(script, tempDir),
      serverCheckpointPath = serverCheckpointPath.toPath(),
      outputAgentCheckpointPath = agentCheckpointPath.toPath(),
      outputIntermediateCheckpointPath = intermediateCheckpointPath.toPath()
    )

    val engine = KotlinServerEngine()
    engine.prepare(context)

    val agentState = ProtoBuf.decodeFromByteArray(AgentState.serializer(), agentCheckpointPath.readBytes())
    val intermediateState =
      ProtoBuf.decodeFromByteArray(IntermediateState.serializer(), intermediateCheckpointPath.readBytes())

    assertEquals(listOf(1.0, 2.0, 3.0), agentState.weights)
    assertEquals(0.1, intermediateState.momentum[0], 0.0001)
    assertEquals(0.2, intermediateState.momentum[1], 0.0001)
    assertEquals(0.3, intermediateState.momentum[2], 0.0001)
  }

  @OptIn(ExperimentalSerializationApi::class)
  @Test
  fun `aggregate combines multiple agent checkpoints`() = runBlocking {
    val script = """
      import kotlinx.serialization.Serializable

      @Serializable
      data class AgentState(val weights: List<Double>)
      @Serializable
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
    """.trimIndent()

    val channel = Channel<ByteString>(capacity = Channel.UNLIMITED)

    // Add multiple agent checkpoints to the channel
    val checkpoint1 = AgentState(weights = listOf(1.0, 2.0, 3.0))
    val checkpoint2 = AgentState(weights = listOf(4.0, 5.0, 6.0))
    val checkpoint3 = AgentState(weights = listOf(7.0, 8.0, 9.0))

    channel.send(ByteString(ProtoBuf.encodeToByteArray(AgentState.serializer(), checkpoint1)))
    channel.send(ByteString(ProtoBuf.encodeToByteArray(AgentState.serializer(), checkpoint2)))
    channel.send(ByteString(ProtoBuf.encodeToByteArray(AgentState.serializer(), checkpoint3)))
    channel.close()

    val engine = KotlinServerEngine()
    val resultBytes = engine.aggregate(compile(script, tempDir), channel)

    val aggregatedState = ProtoBuf.decodeFromByteArray(AggregatedState.serializer(), resultBytes.toByteArray())

    assertEquals(listOf(12.0, 15.0, 18.0), aggregatedState.sumWeights)
    assertEquals(3, aggregatedState.count)
  }

  @OptIn(ExperimentalSerializationApi::class)
  @Test
  fun `aggregate handles empty checkpoints`() = runBlocking {
    val script = """
      import kotlinx.serialization.Serializable

      @Serializable
      data class AgentState(val weights: List<Double>)
      @Serializable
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
    """.trimIndent()

    val channel = Channel<ByteString>(capacity = Channel.UNLIMITED)
    channel.close()

    val engine = KotlinServerEngine()
    val resultBytes = engine.aggregate(compile(script, tempDir), channel)

    val aggregatedState = ProtoBuf.decodeFromByteArray(AggregatedState.serializer(), resultBytes.toByteArray())

    assertEquals(emptyList(), aggregatedState.sumWeights)
    assertEquals(0, aggregatedState.count)
  }

  @OptIn(ExperimentalSerializationApi::class)
  @Test
  fun `finalize combines aggregated and intermediate states`() = runBlocking {
    val script = """
      import kotlinx.serialization.Serializable

      @Serializable
      data class ServerState(val globalWeights: List<Double>, val round: Int)
      @Serializable
      data class AggregatedState(val sumWeights: List<Double>, val count: Int)
      @Serializable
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
    """.trimIndent()

    val aggregatedCheckpointPath = tempDir.resolve("aggregated-${System.nanoTime()}.bin")
    val intermediateCheckpointPath = tempDir.resolve("intermediate-${System.nanoTime()}.bin")
    val serverCheckpointPath = tempDir.resolve("server-${System.nanoTime()}.bin")

    aggregatedCheckpointPath.createNewFile()
    intermediateCheckpointPath.createNewFile()

    val aggregatedState = AggregatedState(sumWeights = listOf(12.0, 15.0, 18.0), count = 3)
    val intermediateState = IntermediateState(momentum = listOf(0.1, 0.2, 0.3))

    aggregatedCheckpointPath.writeBytes(ProtoBuf.encodeToByteArray(AggregatedState.serializer(), aggregatedState))
    intermediateCheckpointPath.writeBytes(ProtoBuf.encodeToByteArray(IntermediateState.serializer(), intermediateState))

    val context = FinalizeEngineContext(
      plan = compile(script, tempDir),
      aggregatedCheckpointPath = aggregatedCheckpointPath.toPath(),
      intermediateCheckpointPath = intermediateCheckpointPath.toPath(),
      outputServerCheckpointPath = serverCheckpointPath.toPath()
    )

    val engine = KotlinServerEngine()
    engine.finalize(context)

    val serverState = ProtoBuf.decodeFromByteArray(ServerState.serializer(), serverCheckpointPath.readBytes())

    assertEquals(listOf(4.1, 5.2, 6.3), serverState.globalWeights)
    assertEquals(1, serverState.round)
  }

  @OptIn(ExperimentalSerializationApi::class)
  @Test
  fun `full server workflow - prepare, aggregate, finalize`() = runBlocking {
    val script = """
      import kotlinx.serialization.Serializable

      @Serializable
      data class ServerState(val globalWeights: List<Double>, val round: Int)
      @Serializable
      data class AgentState(val weights: List<Double>)
      @Serializable
      data class IntermediateState(val momentum: List<Double>)
      @Serializable
      data class AggregatedState(val sumWeights: List<Double>, val count: Int)

      fun prepare(serverState: ServerState): Pair<AgentState, IntermediateState> {
        val agentState = AgentState(serverState.globalWeights)
        val intermediateState = IntermediateState(serverState.globalWeights.map { it * 0.1 })
        return agentState to intermediateState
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
    """.trimIndent()

    val compiledPlan = compile(script, tempDir)
    val engine = KotlinServerEngine()

    // Step 1: Prepare
    val serverCheckpoint1 = tempDir.resolve("server1-${System.nanoTime()}.bin")
    val agentCheckpointOutput = tempDir.resolve("agent-out-${System.nanoTime()}.bin")
    val intermediateCheckpointOutput = tempDir.resolve("intermediate-out-${System.nanoTime()}.bin")

    serverCheckpoint1.createNewFile()
    val initialServerState = ServerState(globalWeights = listOf(10.0, 20.0, 30.0), round = 0)
    serverCheckpoint1.writeBytes(ProtoBuf.encodeToByteArray(ServerState.serializer(), initialServerState))

    val prepareContext = PrepareEngineContext(
      plan = compiledPlan,
      serverCheckpointPath = serverCheckpoint1.toPath(),
      outputAgentCheckpointPath = agentCheckpointOutput.toPath(),
      outputIntermediateCheckpointPath = intermediateCheckpointOutput.toPath()
    )

    engine.prepare(prepareContext)

    // Step 2: Simulate multiple agents training (in real scenario, agents would modify the state)
    val agentState = ProtoBuf.decodeFromByteArray(AgentState.serializer(), agentCheckpointOutput.readBytes())

    // Create modified agent states
    val modifiedAgent1 = AgentState(agentState.weights.map { it + 1.0 })
    val modifiedAgent2 = AgentState(agentState.weights.map { it + 2.0 })
    val modifiedAgent3 = AgentState(agentState.weights.map { it + 3.0 })

    // Step 3: Aggregate
    val channel = Channel<ByteString>(capacity = Channel.UNLIMITED)
    channel.send(ByteString(ProtoBuf.encodeToByteArray(AgentState.serializer(), modifiedAgent1)))
    channel.send(ByteString(ProtoBuf.encodeToByteArray(AgentState.serializer(), modifiedAgent2)))
    channel.send(ByteString(ProtoBuf.encodeToByteArray(AgentState.serializer(), modifiedAgent3)))
    channel.close()

    val aggregatedBytes = engine.aggregate(compiledPlan, channel)

    // Step 4: Finalize
    val aggregatedCheckpoint = tempDir.resolve("aggregated-${System.nanoTime()}.bin")
    aggregatedCheckpoint.writeBytes(aggregatedBytes.toByteArray())

    val serverCheckpoint2 = tempDir.resolve("server2-${System.nanoTime()}.bin")

    val finalizeContext = FinalizeEngineContext(
      plan = compiledPlan,
      aggregatedCheckpointPath = aggregatedCheckpoint.toPath(),
      intermediateCheckpointPath = intermediateCheckpointOutput.toPath(),
      outputServerCheckpointPath = serverCheckpoint2.toPath()
    )

    engine.finalize(finalizeContext)

    val finalServerState = ProtoBuf.decodeFromByteArray(ServerState.serializer(), serverCheckpoint2.readBytes())

    // Agent weights: [11, 21, 31], [12, 22, 32], [13, 23, 33]
    // Sum: [36, 66, 96], Avg: [12, 22, 32]
    // Momentum: [1, 2, 3]
    // Final: [13, 24, 35]
    assertEquals(listOf(13.0, 24.0, 35.0), finalServerState.globalWeights)
    assertEquals(1, finalServerState.round)
  }
}
