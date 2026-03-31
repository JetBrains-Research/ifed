package org.jetbrains.ifed.engine.pytorch.common

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PlanBundleTest {

  private val objectMapper = ObjectMapper().registerKotlinModule()

  @Test
  fun `parsePlanConfig parses config json with datasets`(@TempDir tempDir: Path) {
    val config = mapOf(
      "model_class" to "TestModel",
      "datasets" to mapOf(
        "mnist" to mapOf(
          "input" to listOf(
            mapOf("name" to "image", "dtype" to "float32", "dims" to listOf(28, 28))
          ),
          "target" to mapOf("name" to "label", "dtype" to "int64")
        )
      )
    )
    val configPath = tempDir.resolve("config.json")
    configPath.writeText(objectMapper.writeValueAsString(config))

    val manifest = parsePlanConfig(configPath)

    assertEquals("TestModel", manifest.modelClass)
    val mnistFields = manifest.datasets["mnist"]!!
    assertEquals(DataType.FLOAT32, mnistFields["image"]!!.dtype)
    assertEquals(784, mnistFields["image"]!!.elementsPerRecord)
    assertEquals(DataType.INT64, mnistFields["label"]!!.dtype)
    assertEquals(1, mnistFields["label"]!!.elementsPerRecord)
  }

  @Test
  fun `parsePlanConfigFromJson parses transformer builder`() {
    val config = mapOf(
      "model_class" to "Net",
      "datasets" to mapOf(
        "features" to mapOf(
          "input" to listOf(
            mapOf("name" to "feature", "dtype" to "float32", "dims" to listOf(128))
          ),
          "target" to mapOf("name" to "label", "dtype" to "int64"),
        )
      ),
      "builders" to mapOf(
        "features" to mapOf(
          "kind" to "transformer",
          "base_dataset" to "raw_data",
          "base_schema" to listOf(
            mapOf("name" to "raw_x", "dtype" to "float32"),
            mapOf("name" to "raw_y", "dtype" to "int64"),
          )
        )
      )
    )

    val manifest = parsePlanConfigFromJson(objectMapper.writeValueAsString(config))

    assertEquals(1, manifest.builders.size)
    val builder = manifest.builders["features"]!!
    assertEquals("raw_data", builder.baseDataset)
    assertEquals(2, builder.outputSchema.size)
    assertEquals(DataType.FLOAT32, builder.outputSchema["feature"]!!.dtype)
    assertEquals(128, builder.outputSchema["feature"]!!.elementsPerRecord)
    assertEquals(DataType.INT64, builder.outputSchema["label"]!!.dtype)
    assertEquals(2, builder.baseSchema.size)
    assertEquals(DataType.FLOAT32, builder.baseSchema["raw_x"]!!.dtype)
    assertEquals(DataType.INT64, builder.baseSchema["raw_y"]!!.dtype)
  }

  @Test
  fun `parsePlanConfigFromJson parses generator builder (no base)`() {
    val config = mapOf(
      "model_class" to "Net",
      "datasets" to mapOf(
        "synthetic" to mapOf(
          "input" to listOf(
            mapOf("name" to "x", "dtype" to "float32", "dims" to listOf(10))
          ),
        )
      ),
      "builders" to mapOf(
        "synthetic" to mapOf(
          "kind" to "generator",
        )
      )
    )

    val manifest = parsePlanConfigFromJson(objectMapper.writeValueAsString(config))

    val builder = manifest.builders["synthetic"]!!
    assertNull(builder.baseDataset)
  }

  @Test
  fun `parsePlanConfigFromJson with no builders returns empty map`() {
    val config = mapOf(
      "model_class" to "Net",
      "datasets" to mapOf(
        "train" to mapOf(
          "input" to listOf(mapOf("name" to "x", "dtype" to "float32")),
        )
      )
    )

    val manifest = parsePlanConfigFromJson(objectMapper.writeValueAsString(config))
    assertTrue(manifest.builders.isEmpty())
  }

  @Test
  fun `agent plan bundle round-trips with builder pts`(@TempDir tempDir: Path) = runTest {
    val modelPt = tempDir.resolve("model.pt").also { it.writeText("fake model") }
    val builderPt = tempDir.resolve("transform.pt").also { it.writeText("fake builder") }
    val config = FederateConfigJson(modelClass = "Test")

    val bundle = PytorchAgentPlanBundle(modelPt, config, mapOf("transform" to builderPt))
    val zipPath = tempDir.resolve("agent_plan.pt")
    bundle.save(zipPath)

    PytorchAgentPlanBundle.load(zipPath).use { loaded ->
      assertEquals(1, loaded.builderPts.size)
      assertTrue(loaded.builderPts.containsKey("transform"))
      assertTrue(loaded.builderPts["transform"]!!.toFile().exists())
      assertEquals("fake builder", loaded.builderPts["transform"]!!.toFile().readText())
    }
  }

  @Test
  fun `agent plan bundle round-trips without builders`(@TempDir tempDir: Path) = runTest {
    val modelPt = tempDir.resolve("model.pt").also { it.writeText("fake model") }
    val config = FederateConfigJson(modelClass = "Test")

    val bundle = PytorchAgentPlanBundle(modelPt, config)
    val zipPath = tempDir.resolve("agent_plan.pt")
    bundle.save(zipPath)

    PytorchAgentPlanBundle.load(zipPath).use { loaded ->
      assertTrue(loaded.builderPts.isEmpty())
      assertEquals("Test", loaded.config.modelClass)
    }
  }

  @Test
  fun `server plan bundle round-trips`(@TempDir tempDir: Path) = runTest {
    val serverPy = tempDir.resolve("server.py").also { it.writeText("# server code") }
    val ifedPy = tempDir.resolve("ifed.py").also { it.writeText("# ifed helpers") }

    val bundle = PytorchServerPlanBundle(serverPy, ifedPy)
    val zipPath = tempDir.resolve("server_plan.zip")
    bundle.save(zipPath)

    PytorchServerPlanBundle.load(zipPath).use { loaded ->
      assertTrue(loaded.serverPyPath.toFile().exists())
      assertEquals("# server code", loaded.serverPyPath.toFile().readText())
      assertTrue(loaded.ifedPyPath.toFile().exists())
      assertEquals("# ifed helpers", loaded.ifedPyPath.toFile().readText())
    }
  }

  @Test
  fun `parsePlanConfigFromJson parses scalar fields`() {
    val config = mapOf(
      "model_class" to "Net",
      "datasets" to mapOf(
        "train" to mapOf(
          "input" to listOf(
            mapOf("name" to "x", "dtype" to "float32")
          ),
          "target" to mapOf("name" to "y", "dtype" to "float32")
        )
      )
    )

    val manifest = parsePlanConfigFromJson(objectMapper.writeValueAsString(config))

    assertEquals("Net", manifest.modelClass)
    assertEquals(1, manifest.datasets["train"]!!["x"]!!.elementsPerRecord)
    assertEquals(1, manifest.datasets["train"]!!["y"]!!.elementsPerRecord)
  }
}
