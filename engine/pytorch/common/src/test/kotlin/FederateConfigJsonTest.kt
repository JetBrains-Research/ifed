package org.jetbrains.ifed.engine.pytorch.common

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FederateConfigJsonTest {

  // ---------------------------------------------------------------------------
  // Test 1: parses new format with flat "fields" list
  // ---------------------------------------------------------------------------

  @Test
  fun `parse JSON with new fields format succeeds`() {
    val json = """
      {
        "model_class": "MyModel",
        "flow": { "kind": "train", "local_epochs": 3, "optimizer": { "type": "sgd", "lr": 0.01 } },
        "batch_size": 16,
        "forward_params": ["Iris"],
        "loss_params": ["Iris"],
        "datasets": {
          "Iris": {
            "fields": [
              { "name": "sepal_length", "dtype": "float32" },
              { "name": "species", "dtype": "int64" }
            ]
          }
        }
      }
    """.trimIndent()

    val config = FederateConfigJson.parse(json)

    assertEquals("MyModel", config.modelClass)
    assertEquals(3, config.flow.localEpochs)
    assertEquals(16, config.batchSize)
    assertEquals(listOf("Iris"), config.forwardParams)
    assertEquals(listOf("Iris"), config.lossParams)
    val ds = config.datasets["Iris"]!!
    assertEquals(2, ds.fields.size)
    assertEquals("sepal_length", ds.fields[0].name)
    assertEquals("float32", ds.fields[0].dtype)
    assertEquals("species", ds.fields[1].name)
    assertEquals("int64", ds.fields[1].dtype)
  }

  // ---------------------------------------------------------------------------
  // Test 2: JSON with unknown keys is rejected
  // ---------------------------------------------------------------------------

  @Test
  fun `parse JSON with unknown field is silently ignored (forward-compat)`() {
    // Forward-compat: an older agent reading a newer plan config must not crash on
    // fields it doesn't recognise. Here `loss` was a real field in an earlier
    // schema; current code should ignore it cleanly and parse the rest.
    val json = """
      {
        "model_class": "OldModel",
        "loss": "cross_entropy",
        "flow": { "kind": "train", "local_epochs": 2, "optimizer": { "type": "sgd", "lr": 0.01 } },
        "batch_size": 8,
        "datasets": {
          "Train": {
            "fields": [{ "name": "x", "dtype": "float32" }]
          }
        }
      }
    """.trimIndent()

    val parsed = FederateConfigJson.parse(json)
    assertEquals("OldModel", parsed.modelClass)
    assertEquals(2, parsed.flow.localEpochs)
    assertEquals(8, parsed.batchSize)
  }

  // ---------------------------------------------------------------------------
  // Test 4: default config has sensible defaults — forwardParams/lossParams empty
  // ---------------------------------------------------------------------------

  @Test
  fun `default FederateConfigJson has sensible defaults`() {
    val config = FederateConfigJson()
    assertEquals("", config.modelClass)
    assertEquals(1, config.flow.localEpochs)
    assertEquals(32, config.batchSize)
    assertNull(config.flow.optimizer)
    assertEquals(emptyMap(), config.datasets)
    assertEquals(emptyList(), config.forwardParams)
    assertEquals(emptyList(), config.lossParams)
  }

  // ---------------------------------------------------------------------------
  // Test 5: toPlanConfig reads new fields format into PlanConfig
  // ---------------------------------------------------------------------------

  @Test
  fun `toPlanConfig reads new fields format into PlanConfig`() {
    val json = """
      {
        "model_class": "Net",
        "local_epochs": 1,
        "batch_size": 32,
        "optimizer": { "type": "sgd", "lr": 0.01 },
        "forward_params": ["Iris"],
        "loss_params": ["Iris"],
        "datasets": {
          "Iris": {
            "fields": [
              { "name": "sepal_length", "dtype": "float32" },
              { "name": "species", "dtype": "int64" }
            ]
          }
        }
      }
    """.trimIndent()

    val planConfig = FederateConfigJson.parse(json).toPlanConfig()

    assertEquals("Net", planConfig.modelClass)
    assertEquals(listOf("Iris"), planConfig.forwardParams)
    assertEquals(listOf("Iris"), planConfig.lossParams)
    val fields = planConfig.datasets["Iris"]!!
    assertEquals(DataType.FLOAT32, fields["sepal_length"]!!.dtype)
    assertEquals(1, fields["sepal_length"]!!.elementsPerRecord)
    assertEquals(DataType.INT64, fields["species"]!!.dtype)
    assertEquals(1, fields["species"]!!.elementsPerRecord)
  }

  // ---------------------------------------------------------------------------
  // Test 6: forward_params / loss_params default to empty list when absent
  // ---------------------------------------------------------------------------

  @Test
  fun `parse JSON without forward_params and loss_params defaults to empty lists`() {
    val json = """
      {
        "model_class": "Net",
        "local_epochs": 1,
        "batch_size": 32,
        "optimizer": { "type": "sgd", "lr": 0.01 },
        "datasets": {}
      }
    """.trimIndent()

    val config = FederateConfigJson.parse(json)

    assertEquals(emptyList(), config.forwardParams)
    assertEquals(emptyList(), config.lossParams)
  }

  // ---------------------------------------------------------------------------
  // Test 9: multiple datasets in forward_params / loss_params
  // ---------------------------------------------------------------------------

  @Test
  fun `parse JSON with multiple datasets in forward and loss params`() {
    val json = """
      {
        "model_class": "MultiModel",
        "local_epochs": 2,
        "batch_size": 8,
        "optimizer": { "type": "adam", "lr": 0.001 },
        "forward_params": ["Features", "Aux"],
        "loss_params": ["Features"],
        "datasets": {
          "Features": {
            "fields": [{ "name": "x", "dtype": "float32", "dims": [4] }]
          },
          "Aux": {
            "fields": [{ "name": "flag", "dtype": "int64" }]
          }
        }
      }
    """.trimIndent()

    val config = FederateConfigJson.parse(json)

    assertEquals(listOf("Features", "Aux"), config.forwardParams)
    assertEquals(listOf("Features"), config.lossParams)
    assertEquals(2, config.datasets.size)
  }

  // ---------------------------------------------------------------------------
  // Test 10: toPlanConfig propagates forwardParams/lossParams into PlanConfig
  // ---------------------------------------------------------------------------

  @Test
  fun `toPlanConfig propagates forwardParams and lossParams into PlanConfig`() {
    val config = FederateConfigJson(
      modelClass = "M",
      forwardParams = listOf("A", "B"),
      lossParams = listOf("B"),
    )

    val planConfig = config.toPlanConfig()

    assertEquals(listOf("A", "B"), planConfig.forwardParams)
    assertEquals(listOf("B"), planConfig.lossParams)
  }

  // ---------------------------------------------------------------------------
  // Test 11: field with size=128 produces elementsPerRecord=128
  // ---------------------------------------------------------------------------

  @Test
  fun `field with dims produces correct elementsPerRecord`() {
    val json = """
      {
        "model_class": "Net",
        "local_epochs": 1,
        "batch_size": 32,
        "optimizer": { "type": "sgd", "lr": 0.01 },
        "datasets": {
          "Iris": {
            "fields": [
              { "name": "embedding", "dtype": "float32", "dims": [128] }
            ]
          }
        }
      }
    """.trimIndent()

    val planConfig = FederateConfigJson.parse(json).toPlanConfig()

    assertEquals(128, planConfig.datasets["Iris"]!!["embedding"]!!.elementsPerRecord)
  }

  // ---------------------------------------------------------------------------
  // Test 10: DatasetJson with no fields produces empty field map
  // ---------------------------------------------------------------------------

  @Test
  fun `DatasetJson with no fields produces empty descriptor map`() {
    val config = FederateConfigJson(
      modelClass = "Empty",
      datasets = mapOf("Train" to DatasetJson()),
    )

    val planConfig = config.toPlanConfig()

    assertTrue(planConfig.datasets["Train"]!!.isEmpty())
  }

  // ---------------------------------------------------------------------------
  // RL fields — default values when absent from JSON
  // ---------------------------------------------------------------------------

  @Test
  fun `RL fields default when absent from JSON`() {
    val json = """
      {
        "model_class": "Net",
        "batch_size": 32,
        "datasets": {}
      }
    """.trimIndent()

    val config = FederateConfigJson.parse(json)

    assertEquals(false, config.hasContext)
    assertEquals(emptyList(), config.preprocessParams)
    assertEquals(false, config.preprocessCache)
    assertEquals(4_000_000_000L, config.preprocessContextSizeLimitBytes)

    val planConfig = config.toPlanConfig()
    assertEquals(false, planConfig.hasContext)
    assertEquals(emptyList(), planConfig.preprocessParams)
    assertEquals(false, planConfig.preprocessCache)
    assertEquals(4_000_000_000L, planConfig.preprocessContextSizeLimitBytes)
  }

  @Test
  fun `RL fields survive a full serialize-deserialize round-trip`() {
    val original = FederateConfigJson(
      modelClass = "PpoActorCritic",
      forwardParams = listOf("Rollouts"),
      lossParams = listOf("Rollouts"),
      hasContext = true,
      preprocessParams = listOf("Rollouts"),
      preprocessCache = true,
      preprocessContextSizeLimitBytes = 8_000_000_000L,
    )

    val jsonText = original.toJsonString()
    val roundTripped = FederateConfigJson.parse(jsonText)

    assertEquals(original, roundTripped)
    assertEquals(true, roundTripped.hasContext)
    assertEquals(listOf("Rollouts"), roundTripped.preprocessParams)
    assertEquals(true, roundTripped.preprocessCache)
    assertEquals(8_000_000_000L, roundTripped.preprocessContextSizeLimitBytes)

    assertTrue(jsonText.contains("\"has_context\""))
    assertTrue(jsonText.contains("\"preprocess_params\""))
    assertTrue(jsonText.contains("\"preprocess_cache\""))
    assertTrue(jsonText.contains("\"preprocess_context_size_limit_bytes\""))

    val planConfig = roundTripped.toPlanConfig()
    assertEquals(true, planConfig.hasContext)
    assertEquals(listOf("Rollouts"), planConfig.preprocessParams)
    assertEquals(true, planConfig.preprocessCache)
    assertEquals(8_000_000_000L, planConfig.preprocessContextSizeLimitBytes)
  }
}
