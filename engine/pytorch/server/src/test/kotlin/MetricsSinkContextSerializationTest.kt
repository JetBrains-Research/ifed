package org.jetbrains.ifed.engine.pytorch.server

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import org.jetbrains.ifed.engine.api.server.AggregateEngineContext
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class MetricsSinkContextSerializationTest {

  private val mapper = jacksonObjectMapper()

  private fun aggregateContext(ctx: AggregateEngineContext): Map<String, Any> = buildMap {
    put("agent_state_paths", ctx.agentStatePaths)
    put("aggr_state_path", ctx.aggrStatePath)
    ctx.metricsSinkPath?.let { put("metrics_sink_path", it) }
  }

  @Test
  fun `aggregate context includes metrics_sink_path with value when set`() {
    val ctx = AggregateEngineContext(
      planPath = "/plan.pt",
      agentStatePaths = listOf("/agent.state"),
      aggrStatePath = "/aggr.state",
      taskId = "test-task",
      metricsSinkPath = "/tmp/metrics.json",
    )
    val json = mapper.writeValueAsString(aggregateContext(ctx))
    val parsed = mapper.readValue(json, Map::class.java)
    assertEquals("/tmp/metrics.json", parsed["metrics_sink_path"])
  }

  @Test
  fun `aggregate context omits metrics_sink_path when default`() {
    val ctx = AggregateEngineContext(
      planPath = "/plan.pt",
      agentStatePaths = listOf("/agent.state"),
      aggrStatePath = "/aggr.state",
      taskId = "test-task",
    )
    val json = mapper.writeValueAsString(aggregateContext(ctx))
    val parsed = mapper.readValue(json, Map::class.java)
    assertFalse(parsed.containsKey("metrics_sink_path"), "Key must be absent when null: $json")
  }
}
