package org.jetbrains.ifed.engine.pytorch.common

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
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
        "local_epochs": 3,
        "batch_size": 16,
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

    val config = FederateConfigJson.parse(json)

    assertEquals("MyModel", config.modelClass)
    assertEquals(3, config.localEpochs)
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
        "local_epochs": 2,
        "batch_size": 8,
        "optimizer": { "type": "sgd", "lr": 0.01 },
        "datasets": {
          "Train": {
            "fields": [{ "name": "x", "dtype": "float32" }]
          }
        }
      }
    """.trimIndent()

    val parsed = FederateConfigJson.parse(json)
    assertEquals("OldModel", parsed.modelClass)
    assertEquals(2, parsed.localEpochs)
    assertEquals(8, parsed.batchSize)
  }

  // ---------------------------------------------------------------------------
  // Test 4: default config has sensible defaults — forwardParams/lossParams empty
  // ---------------------------------------------------------------------------

  @Test
  fun `default FederateConfigJson has sensible defaults`() {
    val config = FederateConfigJson()
    assertEquals("", config.modelClass)
    assertEquals(1, config.localEpochs)
    assertEquals(32, config.batchSize)
    assertNull(config.optimizer)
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
        "local_epochs": 1,
        "batch_size": 32,
        "optimizer": { "type": "sgd", "lr": 0.01 },
        "datasets": {}
      }
    """.trimIndent()

    val config = FederateConfigJson.parse(json)

    assertEquals(false, config.hasContext)
    assertEquals(emptyList(), config.excludeParamPrefixes)
    assertEquals(emptyList(), config.preprocessParams)
    assertEquals(false, config.preprocessCache)
    // 4 GiB default — should match the FederateConfigJson primary-constructor
    // default and the C++ FederateConfig default.
    assertEquals(4_000_000_000L, config.preprocessContextSizeLimitBytes)

    val planConfig = config.toPlanConfig()
    assertEquals(false, planConfig.hasContext)
    assertEquals(emptyList(), planConfig.excludeParamPrefixes)
    assertEquals(emptyList(), planConfig.preprocessParams)
    assertEquals(false, planConfig.preprocessCache)
    assertEquals(4_000_000_000L, planConfig.preprocessContextSizeLimitBytes)
  }

  // ---------------------------------------------------------------------------
  // RL fields — full round-trip: serialize then deserialize
  // ---------------------------------------------------------------------------

  @Test
  fun `RL fields survive a full serialize-deserialize round-trip`() {
    val original = FederateConfigJson(
      modelClass = "PpoActorCritic",
      forwardParams = listOf("Rollouts"),
      lossParams = listOf("Rollouts"),
      hasContext = true,
      excludeParamPrefixes = listOf("critic.", "old_policy."),
      preprocessParams = listOf("Rollouts"),
      preprocessCache = true,
      preprocessContextSizeLimitBytes = 8_000_000_000L,
    )

    val jsonText = original.toJsonString()
    val roundTripped = FederateConfigJson.parse(jsonText)

    assertEquals(original, roundTripped)
    assertEquals(true, roundTripped.hasContext)
    assertEquals(listOf("critic.", "old_policy."), roundTripped.excludeParamPrefixes)
    assertEquals(listOf("Rollouts"), roundTripped.preprocessParams)
    assertEquals(true, roundTripped.preprocessCache)
    assertEquals(8_000_000_000L, roundTripped.preprocessContextSizeLimitBytes)

    // Verify JSON key naming (snake_case)
    assertTrue(jsonText.contains("\"has_context\""))
    assertTrue(jsonText.contains("\"exclude_param_prefixes\""))
    assertTrue(jsonText.contains("\"preprocess_params\""))
    assertTrue(jsonText.contains("\"preprocess_cache\""))
    assertTrue(jsonText.contains("\"preprocess_context_size_limit_bytes\""))

    // Verify propagation into PlanConfig
    val planConfig = roundTripped.toPlanConfig()
    assertEquals(true, planConfig.hasContext)
    assertEquals(listOf("critic.", "old_policy."), planConfig.excludeParamPrefixes)
    assertEquals(listOf("Rollouts"), planConfig.preprocessParams)
    assertEquals(true, planConfig.preprocessCache)
    assertEquals(8_000_000_000L, planConfig.preprocessContextSizeLimitBytes)
  }

  // ---------------------------------------------------------------------------
  // Phase-6 Fix 1/2 regression: empty or un-terminated exclude prefixes must
  // be rejected at construction time (CRIT-1 / CRIT-3 / W1).
  // ---------------------------------------------------------------------------

  @Test
  fun `FederateConfigJson rejects empty exclude_param_prefixes entry`() {
    val ex = assertThrows<IllegalArgumentException> {
      FederateConfigJson(excludeParamPrefixes = listOf(""))
    }
    assertTrue(
      ex.message!!.contains("non-empty"),
      "Expected 'non-empty' in error; actual: ${ex.message}",
    )
  }

  @Test
  fun `FederateConfigJson rejects blank exclude_param_prefixes entry`() {
    assertThrows<IllegalArgumentException> {
      FederateConfigJson(excludeParamPrefixes = listOf("   "))
    }
  }

  @Test
  fun `FederateConfigJson rejects exclude_param_prefixes without trailing dot`() {
    val ex = assertThrows<IllegalArgumentException> {
      // A bare name like "ref_model" without a dot is ambiguous — use
      // exclude_param_exact for exact matches instead.
      FederateConfigJson(excludeParamPrefixes = listOf("ref_model"))
    }
    assertTrue(
      ex.message!!.contains("end with '.'"),
      "Expected 'end with .' in error; actual: ${ex.message}",
    )
  }

  @Test
  fun `FederateConfigJson rejects empty exclude_param_exact entry`() {
    assertThrows<IllegalArgumentException> {
      FederateConfigJson(excludeParamExact = listOf(""))
    }
  }

  @Test
  fun `FederateConfigJson rejects exclude_param_exact entry with whitespace`() {
    assertThrows<IllegalArgumentException> {
      FederateConfigJson(excludeParamExact = listOf("w eight"))
    }
  }

  @Test
  fun `FederateConfigJson accepts valid exclude_param_prefixes and exact`() {
    // A happy-path sanity check — mixed prefix and exact entries survive validation.
    val config = FederateConfigJson(
      excludeParamPrefixes = listOf("ref_model.", "old_policy."),
      excludeParamExact = listOf("bias", "frozen.leaf"),
    )
    assertEquals(listOf("ref_model.", "old_policy."), config.excludeParamPrefixes)
    assertEquals(listOf("bias", "frozen.leaf"), config.excludeParamExact)
    val planConfig = config.toPlanConfig()
    assertEquals(listOf("ref_model.", "old_policy."), planConfig.excludeParamPrefixes)
    assertEquals(listOf("bias", "frozen.leaf"), planConfig.excludeParamExact)
  }
}
