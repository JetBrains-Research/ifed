package org.jetbrains.ifed.dataset.common

import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.test.assertEquals
import kotlin.test.assertNull

@Tag("unit")
class DatasetYamlSpecTest {

  // --- Construction and field defaults ---

  @Test
  fun `creates spec with values field`() {
    val records = listOf(mapOf("count" to 1 as Any, "label" to "yes" as Any))
    val spec = DatasetYamlSpec(
      name = "test",
      schema = mapOf("count" to "int32", "label" to "string"),
      values = records,
    )

    assertEquals(records, spec.values)
    assertNull(spec.path)
    assertNull(spec.url)
    assertNull(spec.format)
  }

  @Test
  fun `creates spec with path and format`() {
    val spec = DatasetYamlSpec(
      name = "mnist",
      schema = mapOf("feature" to "float32", "label" to "int32"),
      path = "/data/mnist.safetensors",
      format = "safetensors",
    )

    assertEquals("/data/mnist.safetensors", spec.path)
    assertEquals("safetensors", spec.format)
    assertNull(spec.values)
    assertNull(spec.url)
  }

  @Test
  fun `creates spec with url and format`() {
    val spec = DatasetYamlSpec(
      name = "remote",
      schema = mapOf("x" to "float32"),
      url = "https://example.com/data.safetensors",
      format = "safetensors",
    )

    assertEquals("https://example.com/data.safetensors", spec.url)
    assertEquals("safetensors", spec.format)
    assertNull(spec.values)
    assertNull(spec.path)
  }

  @Test
  fun `creates spec with all null optional fields by default`() {
    val spec = DatasetYamlSpec(name = "empty", schema = mapOf("x" to "int32"))

    assertNull(spec.values)
    assertNull(spec.path)
    assertNull(spec.url)
    assertNull(spec.format)
  }

  @Test
  fun `schema defaults to empty map`() {
    val spec = DatasetYamlSpec(name = "no-schema")

    assertEquals(emptyMap(), spec.schema)
  }

  @Test
  fun `retention defaults to empty RetentionSpec`() {
    val spec = DatasetYamlSpec(name = "test")

    assertNull(spec.retention.maxSizeBytes)
    assertNull(spec.retention.maxAgeHours)
    assertNull(spec.retention.maxWriteRpm)
  }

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
}
