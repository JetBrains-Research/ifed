package org.jetbrains.ifed.engine.pytorch.common

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FederateConfigJsonTest {

  @Test
  fun `availability fields preserve scalar and multidimensional schemas`() {
    val config = FederateConfigJson.parse("""{"datasets":{"Images":{"fields":[
      {"name":"image","type":"float32","shape":[3,32,32]},
      {"name":"label","type":"categorical","shape":[]},
      {"name":"weight","type":"float64"}
    ]}}}""")
    assertEquals(mapOf("image" to "float32[3,32,32]", "label" to "categorical", "weight" to "float64"),
      config.datasets.getValue("Images").availabilityFields())
  }

  @Test
  fun `parse reads model_class and dataset fields`() {
    val json = """
      {
        "model_class": "MyModel",
        "flow": { "kind": "train", "local_epochs": 3, "optimizer": { "type": "sgd", "lr": 0.01 } },
        "batch_size": 16,
        "datasets": {
          "Iris": {
            "fields": [
              { "name": "sepal_length", "type": "float32" },
              { "name": "species", "type": "int64" }
            ]
          }
        }
      }
    """.trimIndent()

    val config = FederateConfigJson.parse(json)

    assertEquals("MyModel", config.modelClass)
    val ds = config.datasets["Iris"]!!
    assertEquals(2, ds.fields.size)
    assertEquals("sepal_length", ds.fields[0].name)
    assertEquals("float32", ds.fields[0].dtype)
    assertEquals("species", ds.fields[1].name)
    assertEquals("int64", ds.fields[1].dtype)
  }

  @Test
  fun `parse ignores unmodeled fields (flow, batch_size, loss) for forward-compat`() {
    // The full contract is owned by the Python SDK; Kotlin only reads model_class
    // and datasets and must ignore everything else cleanly.
    val json = """
      {
        "model_class": "OldModel",
        "loss": "cross_entropy",
        "flow": { "kind": "train", "local_epochs": 2, "optimizer": { "type": "sgd", "lr": 0.01 } },
        "batch_size": 8,
        "datasets": { "Train": { "fields": [{ "name": "x", "type": "float32" }] } }
      }
    """.trimIndent()

    val parsed = FederateConfigJson.parse(json)
    assertEquals("OldModel", parsed.modelClass)
    assertEquals(1, parsed.datasets["Train"]!!.fields.size)
  }

  @Test
  fun `datasetSchemas reads scalar and shaped fields`() {
    val json = """
      {
        "model_class": "Net",
        "datasets": {
          "Iris": {
            "fields": [
              { "name": "sepal_length", "type": "float32" },
              { "name": "embedding", "type": "float32", "shape": [128] },
              { "name": "species", "type": "int64" }
            ]
          }
        }
      }
    """.trimIndent()

    val fields = FederateConfigJson.parse(json).datasetSchemas()["Iris"]!!

    assertEquals(DataType.FLOAT32, fields["sepal_length"]!!.dtype)
    assertEquals(1, fields["sepal_length"]!!.elementsPerRecord)
    assertEquals(128, fields["embedding"]!!.elementsPerRecord)
    assertEquals(DataType.INT64, fields["species"]!!.dtype)
    assertEquals(1, fields["species"]!!.elementsPerRecord)
  }

  @Test
  fun `toFieldDescriptor maps all supported dtype strings`() {
    fun descriptor(type: String) = FieldJson(name = "f", dtype = type).toFieldDescriptor()

    assertEquals(DataType.FLOAT16, descriptor("float16").dtype)
    assertEquals(DataType.BFLOAT16, descriptor("bfloat16").dtype)
    assertEquals(DataType.FLOAT32, descriptor("float32").dtype)
    assertEquals(DataType.FLOAT64, descriptor("float64").dtype)
    assertEquals(DataType.INT8, descriptor("int8").dtype)
    assertEquals(DataType.INT16, descriptor("int16").dtype)
    assertEquals(DataType.INT32, descriptor("int32").dtype)
    assertEquals(DataType.INT64, descriptor("int64").dtype)
    assertEquals(DataType.UINT8, descriptor("uint8").dtype)
    assertEquals(DataType.BOOL, descriptor("bool").dtype)
    assertEquals(DataType.STRING, descriptor("string").dtype)

    val categorical = descriptor("categorical")
    assertEquals(DataType.INT64, categorical.dtype)
    assertTrue(categorical.categorical)
    assertFalse(descriptor("int64").categorical)
  }

  @Test
  fun `toFieldDescriptor rejects unknown dtype`() {
    assertFailsWith<IllegalStateException> {
      FieldJson(name = "f", dtype = "complex128").toFieldDescriptor()
    }
  }

}
