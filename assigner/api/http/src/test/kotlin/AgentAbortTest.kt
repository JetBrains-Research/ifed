package org.jetbrains.ifed.assigner.api.http

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * JSON serialisation / round-trip tests for [AgentAbort] and related types.
 */
class AgentAbortTest {

  private val mapper = jacksonObjectMapper()

  @Test
  fun `AgentAbort round-trips and serializes the expected fields`() {
    val original = AgentAbort(
      agentId = "agent-42",
      taskId = "task-99",
      iterationId = "iter-7",
      iterationNumber = 7L,
      population = "/jetbrains/ij",
      phase = ErrorPhase.FEDERATE,
      category = ErrorCategory.NETWORK,
      timestamp = 1_700_000_000_000L,
    )

    val json = mapper.writeValueAsString(original)
    val roundTripped: AgentAbort = mapper.readValue(json)

    assertEquals(original, roundTripped)
    // JSON contains all expected field names and no surprise fields
    for (field in listOf("agentId", "taskId", "iterationId", "iterationNumber",
                         "population", "phase", "category", "timestamp")) {
      assert(json.contains("\"$field\"")) { "Missing $field in json=$json" }
    }
    assert(!json.contains("\"message\"")) { "Unexpected message field in json=$json" }
  }

  @Test
  fun `all ErrorPhase enum values survive round-trip`() {
    for (phase in ErrorPhase.entries) {
      val report = AgentAbort(
        agentId = "a", taskId = "t", iterationId = "i", iterationNumber = 1L,
        population = "pop", phase = phase, category = ErrorCategory.UNKNOWN, timestamp = 0L,
      )
      val json = mapper.writeValueAsString(report)
      assert(json.contains("\"${phase.name}\"")) { "Phase $phase not serialized as enum name in $json" }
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
      )
      val json = mapper.writeValueAsString(report)
      val roundTripped: AgentAbort = mapper.readValue(json)
      assertEquals(cat, roundTripped.category, "Category $cat did not survive round-trip")
    }
  }

  @Test
  fun `AgentAbortBatch with 3 entries round-trips correctly`() {
    val entries = (1..3).map { n ->
      AgentAbort(
        agentId = "agent-$n", taskId = "task-$n", iterationId = "iter-$n",
        iterationNumber = n.toLong(), population = "pop",
        phase = ErrorPhase.FEDERATE, category = ErrorCategory.NETWORK, timestamp = n * 1000L,
      )
    }
    val batch = AgentAbortBatch(entries)
    val roundTripped: AgentAbortBatch = mapper.readValue(mapper.writeValueAsString(batch))
    assertEquals(batch, roundTripped)
  }

  @Test
  fun `AgentAbortBatch with empty list round-trips and exposes entries field`() {
    val batch = AgentAbortBatch(emptyList())
    val json = mapper.writeValueAsString(batch)
    val roundTripped: AgentAbortBatch = mapper.readValue(json)
    assertEquals(0, roundTripped.entries.size)
    assert(json.contains("\"entries\"")) { "Missing entries field in json=$json" }
  }

  @Test
  fun `TaskErrorStats round-trip preserves all fields`() {
    val stats = TaskErrorStats(
      totalReports = 15,
      totalFailedAgents = 5,
      countsByPhase = mapOf(ErrorPhase.FEDERATE to 10, ErrorPhase.PROPOSE to 5),
      countsByCategory = mapOf(ErrorCategory.NETWORK to 8, ErrorCategory.ENGINE_CRASH to 7),
      perIteration = emptyList(),
    )
    val json = mapper.writeValueAsString(stats)
    val roundTripped: TaskErrorStats = mapper.readValue(json)
    assertEquals(stats, roundTripped)
  }
}
