package org.jetbrains.ifed.dataset.common

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DatasetYamlSpecTest {

  // --- canonicalTypeName ---

  @Test
  fun `canonicalTypeName maps int32 to kotlin Int`() {
    assertEquals("kotlin.Int", canonicalTypeName("int32"))
  }

  @Test
  fun `canonicalTypeName maps int64 to kotlin Long`() {
    assertEquals("kotlin.Long", canonicalTypeName("int64"))
  }

  @Test
  fun `canonicalTypeName maps float32 to kotlin Float`() {
    assertEquals("kotlin.Float", canonicalTypeName("float32"))
  }

  @Test
  fun `canonicalTypeName maps float64 to kotlin Double`() {
    assertEquals("kotlin.Double", canonicalTypeName("float64"))
  }

  @Test
  fun `canonicalTypeName maps string to kotlin String`() {
    assertEquals("kotlin.String", canonicalTypeName("string"))
  }

  @Test
  fun `canonicalTypeName maps bool to kotlin Boolean`() {
    assertEquals("kotlin.Boolean", canonicalTypeName("bool"))
  }

  @Test
  fun `canonicalTypeName passes through fully qualified type names`() {
    assertEquals("com.example.MyType", canonicalTypeName("com.example.MyType"))
  }

  @Test
  fun `canonicalTypeName passes through array type notation`() {
    assertEquals("float32[128]", canonicalTypeName("float32[128]"))
  }

  @Test
  fun `canonicalTypeName throws for type name starting with digit`() {
    assertThrows<IllegalArgumentException> {
      canonicalTypeName("1badtype")
    }
  }

  @Test
  fun `canonicalTypeName throws for type name with spaces`() {
    assertThrows<IllegalArgumentException> {
      canonicalTypeName("bad type")
    }
  }

  @Test
  fun `canonicalTypeName throws for type name with special characters`() {
    assertThrows<IllegalArgumentException> {
      canonicalTypeName("bad-type!")
    }
  }

  @Test
  fun `canonicalTypeName error message contains invalid type name`() {
    val invalidType = "bad type!"
    val ex = assertThrows<IllegalArgumentException> {
      canonicalTypeName(invalidType)
    }
    assertEquals(
      true,
      ex.message.orEmpty().contains(invalidType),
      "Expected error to mention the invalid type name"
    )
  }
  @Test
  fun `the hand-rolled field-name check agrees with the pattern`() {
    val names = listOf(
      // the name from a real IntelliJ trace-collector dataset that the old 64-char bound rejected
      "postprocessing_before_filter_model_analyzed_triggered_filters_proposal_id",
      "x", "_x", "X9", "a_b_c", "_", "a".repeat(192), "a".repeat(1024), "a".repeat(1025),
      "", "9x", "a-b", "a.b", "a b", "a\u0007b", "Ab\u2028",
    )

    for (name in names) {
      assertEquals(
        FIELD_NAME_PATTERN.matches(name),
        isValidFieldName(name),
        "the regex and the hand-rolled check disagree on '${name.take(24)}' (length ${name.length})",
      )
    }
  }

  @Test
  fun `a writable field name can exceed what the agent will report`() {
    // deliberate: a name up to 1024 is writable, but AgentRuntime.isReportable drops the descriptor past 192,
    // so such a dataset stays usable by tasks while disappearing from ifed browse
    assertTrue(FIELD_NAME_PATTERN.matches("a".repeat(1024)))
    assertFalse(FIELD_NAME_PATTERN.matches("a".repeat(1025)))
  }

}
