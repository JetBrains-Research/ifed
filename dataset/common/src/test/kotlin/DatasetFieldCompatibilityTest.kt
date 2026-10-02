package org.jetbrains.ifed.dataset.common

import org.junit.jupiter.api.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DatasetFieldCompatibilityTest {
  @org.junit.jupiter.api.Test
  fun `unsigned and character types widen exactly for pytorch`() {
    kotlin.test.assertTrue(datasetFieldTypesMatch("int32", "kotlin.UShort"))
    kotlin.test.assertTrue(datasetFieldTypesMatch("int64", "kotlin.UInt"))
    kotlin.test.assertTrue(datasetFieldTypesMatch("int32", "kotlin.Char"))
    kotlin.test.assertTrue(datasetFieldTypesMatch("uint8", "kotlin.UByte"))
    kotlin.test.assertTrue(datasetFieldTypesMatch("categorical", "categorical"))
    kotlin.test.assertFalse(datasetFieldTypesMatch("int64", "kotlin.ULong"))
  }

  @Test
  fun `scalar and shaped aliases match without weakening dtype checks`() {
    for ((short, canonical) in listOf(
      "int8" to "kotlin.Byte", "int16" to "kotlin.Short", "int32" to "kotlin.Int",
      "int64" to "kotlin.Long", "float32" to "kotlin.Float", "float64" to "kotlin.Double",
      "bool" to "kotlin.Boolean", "string" to "kotlin.String",
    )) {
      assertTrue(datasetFieldTypesMatch(short, canonical), "$short / $canonical")
      assertTrue(datasetFieldTypesMatch(canonical, short), "$canonical / $short")
      assertTrue(datasetFieldTypesMatch("$short[2,3]", "$canonical[2,3]"))
    }
    assertTrue(datasetFieldTypesMatch("com.example.Record", "com.example.Record"))
    assertFalse(datasetFieldTypesMatch("float32", "string"))
    assertFalse(datasetFieldTypesMatch("float32", "float64"))
    assertFalse(datasetFieldTypesMatch("int64", "int32"))
    assertFalse(datasetFieldTypesMatch("bool", "int32"))
    assertFalse(datasetFieldTypesMatch("com.example.Record", "com.other.Record"))
  }

  @Test
  fun `known shape and rank mismatches do not match`() {
    assertTrue(datasetFieldTypesMatch("float32[2,3]", "float32[2,3]"))
    assertFalse(datasetFieldTypesMatch("float32[2,3]", "float32[6]"))
    assertFalse(datasetFieldTypesMatch("float32[3]", "float32[4]"))
    assertFalse(datasetFieldTypesMatch("float32[1]", "float32"))
    assertFalse(datasetFieldTypesMatch("float32", "float32[1]"))
    assertFalse(datasetFieldTypesMatch("float32[0]", "kotlin.FloatArray"))
    assertFalse(datasetFieldTypesMatch("float32[9999999999999]", "kotlin.FloatArray"))
  }

  @Test
  fun `primitive arrays defer dimensions but still check element type and scalar distinction`() {
    assertTrue(datasetFieldTypesMatch("float32[3]", "kotlin.FloatArray"))
    assertTrue(datasetFieldTypesMatch("float32[2,3]", "kotlin.FloatArray"))
    assertTrue(datasetFieldTypesMatch("kotlin.FloatArray", "float32[3]"))
    assertFalse(datasetFieldTypesMatch("float32[3]", "kotlin.DoubleArray"))
    assertFalse(datasetFieldTypesMatch("float32", "kotlin.FloatArray"))
    assertFalse(datasetFieldTypesMatch("kotlin.FloatArray", "float32"))
  }

  @Test
  fun `categorical fields accept integer codes with compatible dimensions`() {
    for (type in listOf("int8", "int16", "int32", "int64", "uint8", "kotlin.Int", "kotlin.Long")) {
      assertTrue(datasetFieldTypesMatch("categorical", type), type)
      assertTrue(datasetFieldTypesMatch("categorical[3]", "$type[3]"), type)
    }
    assertTrue(datasetFieldTypesMatch("categorical[3]", "kotlin.LongArray"))
    assertFalse(datasetFieldTypesMatch("categorical", "string"))
    assertFalse(datasetFieldTypesMatch("categorical", "float32"))
    assertFalse(datasetFieldTypesMatch("categorical[3]", "int64[4]"))
  }
}
