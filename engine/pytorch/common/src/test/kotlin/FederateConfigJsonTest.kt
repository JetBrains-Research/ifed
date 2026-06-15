package org.jetbrains.ifed.engine.pytorch.common

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class FederateConfigJsonTest {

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
  fun `default FederateConfigJson is empty`() {
    val config = FederateConfigJson()
    assertEquals("", config.modelClass)
    assertEquals(emptyMap(), config.datasets)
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
  fun `datasetSchemas with no fields is empty`() {
    val config = FederateConfigJson(
      modelClass = "Empty",
      datasets = mapOf("Train" to DatasetJson()),
    )

    assertTrue(config.datasetSchemas()["Train"]!!.isEmpty())
  }
}
