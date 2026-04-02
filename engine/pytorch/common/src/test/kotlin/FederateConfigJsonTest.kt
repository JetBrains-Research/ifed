package org.jetbrains.ifed.engine.pytorch.common

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertNotNull

class FederateConfigJsonTest {

  // ---------------------------------------------------------------------------
  // Test 1: parses JSON without "loss" field
  // ---------------------------------------------------------------------------

  @Test
  fun `parse JSON without loss field succeeds`() {
    val json = """
      {
        "model_class": "MyModel",
        "local_epochs": 3,
        "batch_size": 16,
        "optimizer": { "type": "sgd", "lr": 0.01 },
        "datasets": {
          "Train": {
            "input": [{ "name": "x", "dtype": "float32" }],
            "target": { "name": "y", "dtype": "float32" }
          }
        }
      }
    """.trimIndent()

    val config = FederateConfigJson.parse(json)

    assertEquals("MyModel", config.modelClass)
    assertEquals(3, config.localEpochs)
    assertEquals(16, config.batchSize)
  }

  // ---------------------------------------------------------------------------
  // Test 2: JSON with unknown keys is rejected
  // ---------------------------------------------------------------------------

  @Test
  fun `parse JSON with unknown field throws`() {
    val json = """
      {
        "model_class": "OldModel",
        "loss": "cross_entropy",
        "local_epochs": 2,
        "batch_size": 8,
        "optimizer": { "type": "sgd", "lr": 0.01 },
        "datasets": {
          "Train": {
            "input": [{ "name": "x", "dtype": "float32" }],
            "target": { "name": "y", "dtype": "int64" }
          }
        }
      }
    """.trimIndent()

    assertThrows<Exception> { FederateConfigJson.parse(json) }
  }

  // ---------------------------------------------------------------------------
  // Test 3: default config has sensible defaults and no loss-related fields
  // ---------------------------------------------------------------------------

  @Test
  fun `default FederateConfigJson has sensible defaults`() {
    val config = FederateConfigJson()
    assertEquals("", config.modelClass)
    assertEquals(1, config.localEpochs)
    assertEquals(32, config.batchSize)
    assertNull(config.optimizer)
    assertEquals(emptyMap(), config.datasets)
  }
}
