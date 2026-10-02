package org.jetbrains.ifed.assigner.api.http

import org.jetbrains.ifed.engine.api.common.ExecutionStage
import org.jetbrains.ifed.engine.api.common.FailureReason
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * JSON serialisation / round-trip tests for [AgentAbort] and related types.
 *
 * Uses the same Jackson Kotlin module that the rest of the project uses
 * (registered via [jacksonObjectMapper] which calls [registerKotlinModule] internally).
 */
class AgentAbortTest {

  private val mapper = jacksonObjectMapper()

  @Test
  fun `historical reports without diagnostics remain readable`() {
    val report: AgentAbort = mapper.readValue("""{
      "agentId":"a", "taskId":"t", "iterationId":"i", "iterationNumber":1,
      "population":"p", "phase":"FEDERATE", "category":"UNKNOWN", "timestamp":0
    }""")
    assertEquals(null, report.reason)
    assertEquals(null, report.stage)
  }

  // ---- AgentAbort round-trip -------------------------------------

  @Test
  fun `AgentAbort fully-populated round-trip preserves all fields`() {
    val original = AgentAbort(
      agentId = "agent-42",
      taskId = "task-99",
      iterationId = "iter-7",
      iterationNumber = 7L,
      population = "/jetbrains/ij",
      phase = ErrorPhase.FEDERATE,
      category = ErrorCategory.NETWORK,
      timestamp = 1_700_000_000_000L,
      reason = FailureReason.UNKNOWN,
      stage = ExecutionStage.UNKNOWN,
      context = null,
    )

    val json = mapper.writeValueAsString(original)
    val roundTripped: AgentAbort = mapper.readValue(json)

    assertEquals(original, roundTripped)
  }

  @Test
  fun `AgentAbort JSON contains expected field names`() {
    val report = AgentAbort(
      agentId = "a",
      taskId = "t",
      iterationId = "i",
      iterationNumber = 1L,
      population = "pop",
      phase = ErrorPhase.PROPOSE,
      category = ErrorCategory.ENGINE_CRASH,
      timestamp = 12345L,
      reason = FailureReason.UNKNOWN,
      stage = ExecutionStage.UNKNOWN,
      context = null,
    )

    val json = mapper.writeValueAsString(report)

    assert(json.contains("\"agentId\"")) { "Missing agentId field, json=$json" }
    assert(json.contains("\"taskId\"")) { "Missing taskId field, json=$json" }
    assert(json.contains("\"iterationId\"")) { "Missing iterationId field, json=$json" }
    assert(json.contains("\"iterationNumber\"")) { "Missing iterationNumber field, json=$json" }
    assert(json.contains("\"population\"")) { "Missing population field, json=$json" }
    assert(json.contains("\"phase\"")) { "Missing phase field, json=$json" }
    assert(json.contains("\"category\"")) { "Missing category field, json=$json" }
    assert(json.contains("\"timestamp\"")) { "Missing timestamp field, json=$json" }
    assert(!json.contains("\"message\"")) { "Unexpected message field present, json=$json" }
  }

  @Test
  fun `AgentAbort phase serialized as string enum name`() {
    val report = AgentAbort(
      agentId = "a", taskId = "t", iterationId = "i", iterationNumber = 1L,
      population = "pop", phase = ErrorPhase.UPLOAD, category = ErrorCategory.UNKNOWN, timestamp = 0L,
      reason = FailureReason.UNKNOWN,
      stage = ExecutionStage.UNKNOWN,
      context = null,
    )
    val json = mapper.writeValueAsString(report)
    assert(json.contains("\"UPLOAD\"")) { "Expected enum name UPLOAD in json, got: $json" }
  }

  @Test
  fun `all ErrorPhase enum values survive round-trip`() {
    for (phase in ErrorPhase.entries) {
      val report = AgentAbort(
        agentId = "a", taskId = "t", iterationId = "i", iterationNumber = 1L,
        population = "pop", phase = phase, category = ErrorCategory.UNKNOWN, timestamp = 0L,
        reason = FailureReason.UNKNOWN,
        stage = ExecutionStage.UNKNOWN,
        context = null,
      )
      val json = mapper.writeValueAsString(report)
      val roundTripped: AgentAbort = mapper.readValue(json)
      assertEquals(phase, roundTripped.phase, "Phase $phase did not survive round-trip")
    }
  }

  @Test
  fun `all ErrorCategory enum values survive round-trip`() {
    for (cat in ErrorCategory.entries) {
      val report = AgentAbort(
        agentId = "a", taskId = "t", iterationId = "i", iterationNumber = 1L,
        population = "pop", phase = ErrorPhase.FEDERATE, category = cat, timestamp = 0L,
        reason = FailureReason.UNKNOWN,
        stage = ExecutionStage.UNKNOWN,
        context = null,
      )
      val json = mapper.writeValueAsString(report)
      val roundTripped: AgentAbort = mapper.readValue(json)
      assertEquals(cat, roundTripped.category, "Category $cat did not survive round-trip")
    }
  }

  // ---- AgentAbortBatch round-trip ---------------------------------

  @Test
  fun `AgentAbortBatch with 3 entries round-trips correctly`() {
    val entries = (1..3).map { n ->
      AgentAbort(
        agentId = "agent-$n",
        taskId = "task-$n",
        iterationId = "iter-$n",
        iterationNumber = n.toLong(),
        population = "pop",
        phase = ErrorPhase.FEDERATE,
        category = ErrorCategory.NETWORK,
        timestamp = n * 1000L,
        reason = FailureReason.UNKNOWN,
        stage = ExecutionStage.UNKNOWN,
        context = null,
      )
    }
    val batch = AgentAbortBatch(entries)

    val json = mapper.writeValueAsString(batch)
    val roundTripped: AgentAbortBatch = mapper.readValue(json)

    assertEquals(3, roundTripped.entries.size)
    assertEquals(batch, roundTripped)
  }

  @Test
  fun `AgentAbortBatch with empty list round-trips correctly`() {
    val batch = AgentAbortBatch(emptyList())
    val json = mapper.writeValueAsString(batch)
    val roundTripped: AgentAbortBatch = mapper.readValue(json)
    assertEquals(0, roundTripped.entries.size)
  }

  @Test
  fun `AgentAbortBatch JSON has entries array`() {
    val batch = AgentAbortBatch(emptyList())
    val json = mapper.writeValueAsString(batch)
    assert(json.contains("\"entries\"")) { "Missing entries field, json=$json" }
  }

  // ---- TaskErrorStats round-trip ---------------------------------------

  @Test
  fun `TaskErrorStats round-trip preserves all fields`() {
    val stats = TaskErrorStats(
      totalReports = 15,
      totalFailedAgents = 5,
      countsByPhase = mapOf(ErrorPhase.FEDERATE to 10, ErrorPhase.PROPOSE to 5),
      countsByCategory = mapOf(ErrorCategory.NETWORK to 8, ErrorCategory.ENGINE_CRASH to 7),
      perIteration = emptyList(),
      diagnostics = emptyList(),
    )
    val json = mapper.writeValueAsString(stats)
    val roundTripped: TaskErrorStats = mapper.readValue(json)
    assertEquals(stats, roundTripped)
  }
}
