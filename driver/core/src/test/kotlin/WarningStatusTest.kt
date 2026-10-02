package org.jetbrains.ifed.driver.core

import org.jetbrains.ifed.assigner.api.http.*
import org.jetbrains.ifed.common.serialize.jsonMapper
import org.jetbrains.ifed.driver.api.http.FederatedTaskStatus
import org.jetbrains.ifed.engine.api.common.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Assertions.assertEquals

class WarningStatusTest {
  @Test
  fun `HTTP status warning totals survive serialization`() {
    val warning = ExecutionWarning(WarningReason.MPS_PRECISION_REDUCED, ExecutionStage.TRAINING, null)
    val iterations = listOf(1L, 2L).map { IterationErrorStats(it, 0, 0, emptyMap(), emptyMap(), emptyList(),
      emptyList(), listOf(WarningCount(warning, 2))) }
    val status = FederatedTaskStatus("task", null, null,
      errors = TaskErrorStats(0, 0, emptyMap(), emptyMap(), iterations, emptyList()))
    val mapper = jsonMapper()
    val encoded = mapper.writeValueAsString(status)
    assertEquals(4, mapper.readTree(encoded)["warnings"][0]["count"].asInt())
    assertEquals(status.warnings, mapper.readValue(encoded, FederatedTaskStatus::class.java).warnings)
  }
}
