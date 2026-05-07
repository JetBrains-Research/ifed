package org.jetbrains.ifed.engine.kotlin.server

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.ExperimentalSerializationApi
import org.jetbrains.ifed.engine.kotlin.common.AggregatedState
import org.jetbrains.ifed.engine.api.server.AggregateEngineContext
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
  fun `aggregate handles empty states`() = runBlocking {
    val code = """
      data class AgentState(val weights: List<Double>)
      data class AggregatedState(val sumWeights: List<Double>, val count: Int)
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
    """

    val aggrStatePath = tempDir.resolve("aggr.state").toPath()
    val context = AggregateEngineContext(
      planPath = compile(code, tempDir).toString(),
      agentStatePaths = emptyList(),
      aggrStatePath = aggrStatePath.toString()
    )

    engine.aggregate(context)
    val aggregatedState = AggregatedState.load(aggrStatePath)
    assertEquals(emptyList(), aggregatedState.sumWeights)
    assertEquals(0, aggregatedState.count)
  }
}
