package org.jetbrains.ifed.engine.api.agent

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test

@Tag("unit")
class DiagnosticTypesTest {

  @Test
  fun `DiagnoseResult round-trip preserves fields`() {
    val original = DiagnoseResult(engineType = "KOTLIN", available = true)
    val json = Json.encodeToString(original)
    val decoded = Json.decodeFromString<DiagnoseResult>(json)
    assertEquals("KOTLIN", decoded.engineType)
    assertEquals(true, decoded.available)
    assertNull(decoded.error)
  }

  @Test
  fun `DiagnoseResponse round-trip with engines and sandboxHeapMb`() {
    val original = DiagnoseResponse(
      engines = listOf(
        DiagnoseResult("KOTLIN", true),
        DiagnoseResult("PYTORCH", false, "missing libs"),
      ),
      sandboxHeapMb = 512,
    )
    val json = Json.encodeToString(original)
    val decoded = Json.decodeFromString<DiagnoseResponse>(json)
    assertEquals(2, decoded.engines.size)
    assertEquals(512, decoded.sandboxHeapMb)
  }

  @Test
  fun `DiagnoseResponse defaults to empty`() {
    val response = DiagnoseResponse()
    assertTrue(response.engines.isEmpty())
    assertNull(response.sandboxHeapMb)
  }
}
