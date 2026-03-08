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

    assertEquals(setOf("myDataset"), fieldsSingle.keys)
    assertEquals(mapOf("value" to "kotlin.Int"), fieldsSingle["myDataset"])

    val codeMultiple = """
      data class AgentState(val count: Int)
      data class DataRecord(val value: Int)

      fun federate(state: AgentState, trainData: Sequence<DataRecord>, testData: Sequence<DataRecord>): AgentState {
        return AgentState(state.count + trainData.count() + testData.count())
      }
    """

    val planBytesMultiple = compile(codeMultiple, tempDir, "PlanMultiple.kt")
    val parsedPlanMultiple = ParsedPlan(planBytesMultiple)
    val fieldsMultiple = parsedPlanMultiple.getDatasetFields()

    assertEquals(setOf("trainData", "testData"), fieldsMultiple.keys)
    assertEquals(mapOf("value" to "kotlin.Int"), fieldsMultiple["trainData"])
    assertEquals(mapOf("value" to "kotlin.Int"), fieldsMultiple["testData"])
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
