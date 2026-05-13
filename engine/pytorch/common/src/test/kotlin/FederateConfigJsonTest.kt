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

  // ---------------------------------------------------------------------------
  // Train/test split & evaluation redesign — shuffle and evaluate fields
  // ---------------------------------------------------------------------------

  @Test
  fun `parse JSON with shuffle=true reads correctly`() {
    val json = """
      {
        "model_class": "Net",
        "flow": { "kind": "train", "local_epochs": 1, "optimizer": { "type": "sgd", "lr": 0.01 }, "shuffle": true },
        "batch_size": 32,
        "datasets": {}
      }
    """.trimIndent()

    val config = FederateConfigJson.parse(json)

    assertEquals(true, config.flow.shuffle)
  }

  @Test
  fun `parse JSON with shuffle=false reads correctly`() {
    val json = """
      {
        "model_class": "Net",
        "flow": { "kind": "train", "local_epochs": 1, "optimizer": { "type": "sgd", "lr": 0.01 }, "shuffle": false },
        "batch_size": 32,
        "datasets": {}
      }
    """.trimIndent()

    val config = FederateConfigJson.parse(json)

    assertEquals(false, config.flow.shuffle)
  }

  @Test
  fun `shuffle defaults to true when absent from JSON`() {
    val json = """
      {
        "model_class": "Net",
        "flow": { "kind": "train", "local_epochs": 1, "optimizer": { "type": "sgd", "lr": 0.01 } },
        "batch_size": 32,
        "datasets": {}
      }
    """.trimIndent()

    val config = FederateConfigJson.parse(json)

    assertEquals(true, config.flow.shuffle)
  }

  @Test
  fun `default FlowJson has shuffle=true`() {
    assertEquals(true, FlowJson().shuffle)
  }

  @Test
  fun `evaluate defaults to null when absent from JSON`() {
    val json = """
      {
        "model_class": "Net",
        "flow": { "kind": "train", "local_epochs": 1, "optimizer": { "type": "sgd", "lr": 0.01 } },
        "batch_size": 32,
        "datasets": {}
      }
    """.trimIndent()

    val config = FederateConfigJson.parse(json)

    assertNull(config.flow.evaluate)
  }

  @Test
  fun `default FlowJson has evaluate=null`() {
    val flow = FlowJson()

    assertNull(flow.evaluate)
  }

  @Test
  fun `parse JSON with evaluate block reads stage and dataset_frac`() {
    val json = """
      {
        "model_class": "Net",
        "flow": {
          "kind": "train",
          "local_epochs": 1,
          "optimizer": { "type": "sgd", "lr": 0.01 },
          "evaluate": { "stage": 4, "dataset_frac": 0.2 }
        },
        "batch_size": 32,
        "datasets": {}
      }
    """.trimIndent()

    val config = FederateConfigJson.parse(json)

    assertEquals(4, config.flow.evaluate!!.stage)
    assertEquals(0.2, config.flow.evaluate!!.datasetFrac)
  }

  @Test
  fun `parse JSON with evaluate block parses without error`() {
    val json = """
      {
        "model_class": "Net",
        "flow": {
          "kind": "train",
          "local_epochs": 1,
          "optimizer": { "type": "sgd", "lr": 0.01 },
          "evaluate": { "stage": 1, "dataset_frac": 0.1 }
        },
        "batch_size": 32,
        "datasets": {}
      }
    """.trimIndent()

    FederateConfigJson.parse(json)
  }

  @Test
  fun `evaluate block round-trips through serialize-deserialize`() {
    val original = FederateConfigJson(
      modelClass = "EvalNet",
      flow = FlowJson(
        kind = "train",
        localEpochs = 2,
        shuffle = false,
        evaluate = EvaluateJson(stage = 4, datasetFrac = 0.2),
      ),
    )

    val roundTripped = FederateConfigJson.parse(original.toJsonString())

    assertEquals(original.flow.evaluate, roundTripped.flow.evaluate)
    assertEquals(4, roundTripped.flow.evaluate!!.stage)
    assertEquals(0.2, roundTripped.flow.evaluate!!.datasetFrac)
    assertEquals(false, roundTripped.flow.shuffle)
  }

  @Test
  fun `evaluate block serializes expected keys`() {
    val config = FederateConfigJson(
      modelClass = "Net",
      flow = FlowJson(evaluate = EvaluateJson(stage = 4, datasetFrac = 0.2)),
    )

    val jsonText = config.toJsonString()

    assertTrue(jsonText.contains("\"evaluate\""))
    assertTrue(jsonText.contains("\"dataset_frac\""))
    assertTrue(jsonText.contains("\"stage\""))
  }

  @Test
  fun `toPlanConfig succeeds when evaluate block is present`() {
    val config = FederateConfigJson(
      modelClass = "Net",
      flow = FlowJson(
        kind = "train",
        evaluate = EvaluateJson(stage = 4, datasetFrac = 0.2),
      ),
    )

    val planConfig = config.toPlanConfig()

    assertEquals("Net", planConfig.modelClass)
  }

  @Test
  fun `backward compat - JSON without shuffle and evaluate parses with defaults`() {
    // Old plan JSON produced before the train/test split redesign
    val json = """
      {
        "model_class": "LegacyModel",
        "flow": { "kind": "train", "local_epochs": 5, "optimizer": { "type": "sgd", "lr": 0.05 } },
        "batch_size": 64,
        "datasets": {
          "Train": { "fields": [{ "name": "x", "dtype": "float32" }] }
        }
      }
    """.trimIndent()

    val config = FederateConfigJson.parse(json)

    assertEquals(true, config.flow.shuffle)
    assertNull(config.flow.evaluate)
  }

  @Test
  fun `EvaluateJson default stage is 0`() {
    assertEquals(0, EvaluateJson().stage)
  }

  @Test
  fun `EvaluateJson default datasetFrac is 0`() {
    assertEquals(0.0, EvaluateJson().datasetFrac)
  }

  @Test
  fun `parse JSON with BEFORE_TRAIN stage value 1 reads correctly`() {
    val json = """
      {
        "model_class": "Net",
        "flow": {
          "kind": "train",
          "local_epochs": 1,
          "optimizer": { "type": "sgd", "lr": 0.01 },
          "evaluate": { "stage": 1, "dataset_frac": 0.15 }
        },
        "batch_size": 32,
        "datasets": {}
      }
    """.trimIndent()

    val config = FederateConfigJson.parse(json)

    assertEquals(1, config.flow.evaluate!!.stage)
  }

  @Test
  fun `parse JSON with AFTER_EPOCH stage value 2 reads correctly`() {
    val json = """
      {
        "model_class": "Net",
        "flow": {
          "kind": "train",
          "local_epochs": 1,
          "optimizer": { "type": "sgd", "lr": 0.01 },
          "evaluate": { "stage": 2, "dataset_frac": 0.1 }
        },
        "batch_size": 32,
        "datasets": {}
      }
    """.trimIndent()

    val config = FederateConfigJson.parse(json)

    assertEquals(2, config.flow.evaluate!!.stage)
  }

  @Test
  fun `parse JSON with combined stages BEFORE_TRAIN and AFTER_TRAIN (stage=5) reads correctly`() {
    // IntFlag combination: BEFORE_TRAIN(1) | AFTER_TRAIN(4) = 5
    val json = """
      {
        "model_class": "Net",
        "flow": {
          "kind": "train",
          "local_epochs": 1,
          "optimizer": { "type": "sgd", "lr": 0.01 },
          "evaluate": { "stage": 5, "dataset_frac": 0.2 }
        },
        "batch_size": 32,
        "datasets": {}
      }
    """.trimIndent()

    val config = FederateConfigJson.parse(json)

    assertEquals(5, config.flow.evaluate!!.stage)
  }
}
