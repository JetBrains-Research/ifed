package org.jetbrains.ifed.engine.kotlin.common

import org.jetbrains.ifed.tool.compile
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

class ParsedPlanTest {
  @TempDir
  lateinit var tempDir: File

  @Test
  fun `getDatasetFields extracts dataset fields from federate function`() {
    val codeSingle = """
      data class AgentState(val count: Int)
      data class DataRecord(val value: Int)

      fun federate(state: AgentState, myDataset: Sequence<DataRecord>): AgentState {
        return AgentState(state.count + myDataset.count())
      }
    """

    val planBytesSingle = compile(codeSingle, tempDir, "Plan.kt")
    val parsedPlanSingle = ParsedPlan(planBytesSingle)
    val fieldsSingle = parsedPlanSingle.getDatasetFields()

    // Dataset name inferred from DataRecord -> "Data"
    assertEquals(setOf("Data"), fieldsSingle.keys)
    assertEquals(mapOf("value" to "kotlin.Int"), fieldsSingle["Data"])

    val codeMultiple = """
      data class AgentState(val count: Int)
      data class TrainRecord(val value: Int)
      data class TestRecord(val score: Float)

      fun federate(state: AgentState, trainData: Sequence<TrainRecord>, testData: Sequence<TestRecord>): AgentState {
        return AgentState(state.count + trainData.count() + testData.count())
      }
    """

    val planBytesMultiple = compile(codeMultiple, tempDir, "PlanMultiple.kt")
    val parsedPlanMultiple = ParsedPlan(planBytesMultiple)
    val fieldsMultiple = parsedPlanMultiple.getDatasetFields()

    // Dataset names from record classes: TrainRecord -> "Train", TestRecord -> "Test"
    assertEquals(setOf("Train", "Test"), fieldsMultiple.keys)
    assertEquals(mapOf("value" to "kotlin.Int"), fieldsMultiple["Train"])
    assertEquals(mapOf("score" to "kotlin.Float"), fieldsMultiple["Test"])
  }

  @Test
  fun `getDatasetFields handles federate function with no dataset parameters`() {
    val code = """
      data class AgentState(val count: Int)

      fun federate(state: AgentState): AgentState {
        return AgentState(state.count + 1)
      }
    """

    val planBytes = compile(code, tempDir, "PlanNoDataset.kt")
    val parsedPlan = ParsedPlan(planBytes)
    val fields = parsedPlan.getDatasetFields()

    assertEquals(emptyMap(), fields)
  }
}
