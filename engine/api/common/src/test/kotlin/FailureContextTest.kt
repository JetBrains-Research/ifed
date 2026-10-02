package org.jetbrains.ifed.engine.api.common

import org.junit.jupiter.api.Test
import kotlin.test.*

class FailureContextTest {
  @Test
  fun `model subjects and complex types roundtrip without dataset names`() {
    for (subject in listOf(DiagnosticSubject.MODEL_PARAMETER, DiagnosticSubject.MODEL_BUFFER)) {
      val field = DiagnosticField(subject, null, "net.weight")
      val context = FailureContext(null, listOf(FieldObservation(field, null,
        TensorDescription(DiagnosticType.COMPLEX128, listOf(2, 4)))))
      assertEquals(context, decodeFailureContext(encodeFailureContext(context)))
      assertFalse(field.copy(dataset = "Private").valid())
      assertTrue(field.label().endsWith("[\"net.weight\"]"))
    }
  }

  private val field = FieldObservation(DiagnosticField(DiagnosticSubject.DATASET_FIELD, "Iris", "features"),
    TensorDescription(DiagnosticType.FLOAT32, listOf(4)), TensorDescription(DiagnosticType.STRING, emptyList()))

  @Test
  fun `retry evidence roundtrips and absent historical field stays unknown`() {
    for (exhausted in listOf(null, false, true)) {
      val context = FailureContext(null, emptyList(), exhausted)
      assertEquals(context, decodeFailureContext(encodeFailureContext(context)))
    }
    assertNull(decodeFailureContext("""{"location":null,"fields":[]}""")!!.retriesExhausted)
  }

  @Test
  fun `context roundtrip keeps public metadata only`() {
    val context = FailureContext(SourceLocation("tasks/plan.py", "source", 42), listOf(field))
    assertEquals(context, decodeFailureContext(encodeFailureContext(context)))
    assertEquals(TensorDescription(DiagnosticType.STRING, emptyList()), describeDiagnosticValue("PRIVATE_SENTINEL"))
    assertEquals(TensorDescription(DiagnosticType.INT32, listOf(2, 2)), describeDiagnosticValue(listOf(listOf(1, 2), listOf(3, 4))))
    val privateObject = object { override fun toString(): String = error("must not inspect values") }
    assertEquals(TensorDescription(DiagnosticType.UNKNOWN, null), describeDiagnosticValue(privateObject))
  }

  @Test
  fun `cyclic and branching values have bounded inspection`() {
    val cycle = mutableListOf<Any>()
    cycle.add(cycle)
    assertEquals(DiagnosticType.UNKNOWN, describeDiagnosticValue(cycle).dtype)
    var tree: Any = 1
    repeat(16) { tree = List(64) { tree } }
    assertEquals(DiagnosticType.UNKNOWN, describeDiagnosticValue(tree).dtype)
  }

  @Test
  fun `invalid and unbounded metadata is discarded`() {
    val good = FailureContext(null, listOf(field))
    for (location in listOf(SourceLocation("/private/plan.py", "source", 1), SourceLocation("../plan.py", "source", 1),
      SourceLocation("plan.py", "source\nprivate", 1), SourceLocation("plan.py", "source", 0))) {
      assertEquals("", encodeFailureContext(good.copy(location = location)))
    }
    assertFalse(good.copy(fields = List(9) { field }).valid())
    assertFalse(good.copy(fields = listOf(field, field)).valid())
    assertFalse(field.copy(actual = TensorDescription(DiagnosticType.INT64, listOf(-1))).valid())
    assertNull(decodeFailureContext("{\"location\":null,\"fields\":[],\"message\":\"secret\"}"))
    assertNull(decodeFailureContext("x".repeat(FailureContext.MAX_BYTES + 1)))
    assertNull(decodeFailureContext(encodeFailureContext(good).replace("\"STRING\"", "1")))
  }
}
