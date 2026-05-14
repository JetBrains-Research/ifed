package org.jetbrains.ifed.engine.pytorch.common

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class PlanBundleTest {

  private val objectMapper = ObjectMapper().registerKotlinModule()

  @Test
  fun `parsePlanConfig parses config json with datasets`(@TempDir tempDir: Path) {
    val config = mapOf(
      "model_class" to "TestModel",
      "forward_params" to listOf("mnist"),
      "loss_params" to listOf("mnist"),
      "datasets" to mapOf(
        "mnist" to mapOf(
          "fields" to listOf(
            mapOf("name" to "image", "dtype" to "float32", "dims" to listOf(28, 28)),
            mapOf("name" to "label", "dtype" to "int64")
          )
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
  fun `agent plan bundle round-trips without converters`(@TempDir tempDir: Path) = runTest {
    val modelPt = tempDir.resolve("model.pt").also { it.writeText("fake model") }
    val config = FederateConfigJson(modelClass = "Test")

    val bundle = PytorchAgentPlanBundle(modelPt, config)
    val zipPath = tempDir.resolve("agent_plan.pt")
    bundle.save(zipPath)

    PytorchAgentPlanBundle.load(zipPath).use { loaded ->
      assertTrue(loaded.converterPts.isEmpty())
      assertEquals("Test", loaded.config.modelClass)
    }
  }

  @Test
  fun `server plan bundle round-trips`(@TempDir tempDir: Path) = runTest {
    val serverPy = tempDir.resolve("server.py").also { it.writeText("# server code") }
    val pyproject = tempDir.resolve("pyproject.toml").also { it.writeText("[project]\nname = \"test\"\n") }

    val bundle = PytorchServerPlanBundle(serverPy, pyprojectPath = pyproject)
    val zipPath = tempDir.resolve("server_plan.zip")
    bundle.save(zipPath)

    PytorchServerPlanBundle.load(zipPath).use { loaded ->
      assertTrue(loaded.serverPyPath.toFile().exists())
      assertEquals("# server code", loaded.serverPyPath.toFile().readText())
    }
  }

  @Test
  fun `parsePlanConfigFromJson parses scalar fields`() {
    val config = mapOf(
      "model_class" to "Net",
      "datasets" to mapOf(
        "train" to mapOf(
          "fields" to listOf(
            mapOf("name" to "x", "dtype" to "float32"),
            mapOf("name" to "y", "dtype" to "float32")
          )
        )
      )
    )

    val manifest = parsePlanConfigFromJson(objectMapper.writeValueAsString(config))

    assertEquals("Net", manifest.modelClass)
    assertEquals(1, manifest.datasets["train"]!!["x"]!!.elementsPerRecord)
    assertEquals(1, manifest.datasets["train"]!!["y"]!!.elementsPerRecord)
  }

  // ---------------------------------------------------------------------------
  // New-format tests: flat "fields" list, forwardParams, lossParams
  // ---------------------------------------------------------------------------

  @Test
  fun `parsePlanConfigFromJson parses new fields format`() {
    val config = mapOf(
      "model_class" to "IrisNet",
      "forward_params" to listOf("Iris"),
      "loss_params" to listOf("Iris"),
      "datasets" to mapOf(
        "Iris" to mapOf(
          "fields" to listOf(
            mapOf("name" to "sepal_length", "dtype" to "float32"),
            mapOf("name" to "species", "dtype" to "int64")
          )
        )
      )
    )

    val manifest = parsePlanConfigFromJson(objectMapper.writeValueAsString(config))

    assertEquals("IrisNet", manifest.modelClass)
    assertEquals(listOf("Iris"), manifest.forwardParams)
    assertEquals(listOf("Iris"), manifest.lossParams)
    val fields = manifest.datasets["Iris"]!!
    assertEquals(DataType.FLOAT32, fields["sepal_length"]!!.dtype)
    assertEquals(1, fields["sepal_length"]!!.elementsPerRecord)
    assertEquals(DataType.INT64, fields["species"]!!.dtype)
  }

  @Test
  fun `parsePlanConfigFromJson parses new format with shaped field`() {
    val config = mapOf(
      "model_class" to "Net",
      "forward_params" to listOf("Features"),
      "loss_params" to listOf("Features"),
      "datasets" to mapOf(
        "Features" to mapOf(
          "fields" to listOf(
            mapOf("name" to "embedding", "dtype" to "float32", "dims" to listOf(128)),
            mapOf("name" to "label", "dtype" to "int64")
          )
        )
      )
    )

    val manifest = parsePlanConfigFromJson(objectMapper.writeValueAsString(config))

    val fields = manifest.datasets["Features"]!!
    assertEquals(128, fields["embedding"]!!.elementsPerRecord)
    assertEquals(1, fields["label"]!!.elementsPerRecord)
  }

  @Test
  fun `parsePlanConfigFromJson new format with no forward_params defaults to empty lists`() {
    val config = mapOf(
      "model_class" to "Net",
      "datasets" to mapOf(
        "Train" to mapOf(
          "fields" to listOf(
            mapOf("name" to "x", "dtype" to "float32")
          )
        )
      )
    )

    val manifest = parsePlanConfigFromJson(objectMapper.writeValueAsString(config))

    assertEquals(emptyList<String>(), manifest.forwardParams)
    assertEquals(emptyList<String>(), manifest.lossParams)
  }

  @Test
  fun `parsePlanConfigFromJson parses multiple datasets in new format`() {
    val config = mapOf(
      "model_class" to "MultiModel",
      "forward_params" to listOf("Features", "Aux"),
      "loss_params" to listOf("Features"),
      "datasets" to mapOf(
        "Features" to mapOf(
          "fields" to listOf(mapOf("name" to "x", "dtype" to "float32"))
        ),
        "Aux" to mapOf(
          "fields" to listOf(mapOf("name" to "flag", "dtype" to "int64"))
        )
      )
    )

    val manifest = parsePlanConfigFromJson(objectMapper.writeValueAsString(config))

    assertEquals(listOf("Features", "Aux"), manifest.forwardParams)
    assertEquals(listOf("Features"), manifest.lossParams)
    assertEquals(2, manifest.datasets.size)
    assertNotNull(manifest.datasets["Features"])
    assertNotNull(manifest.datasets["Aux"])
  }


  @Test
  fun `agent plan bundle round-trips with new format config`(@TempDir tempDir: Path) = runTest {
    val modelPt = tempDir.resolve("model.pt").also { it.writeText("fake model") }
    val config = FederateConfigJson(
      modelClass = "IrisNet",
      forwardParams = listOf("Iris"),
      lossParams = listOf("Iris"),
      datasets = mapOf(
        "Iris" to DatasetJson(
          fields = listOf(
            FieldJson(name = "sepal_length", dtype = "float32"),
            FieldJson(name = "species", dtype = "int64"),
          )
        )
      )
    )

    val bundle = PytorchAgentPlanBundle(modelPt, config)
    val zipPath = tempDir.resolve("agent_plan.pt")
    bundle.save(zipPath)

    PytorchAgentPlanBundle.load(zipPath).use { loaded ->
      assertEquals("IrisNet", loaded.config.modelClass)
      assertEquals(listOf("Iris"), loaded.config.forwardParams)
      assertEquals(listOf("Iris"), loaded.config.lossParams)
      val ds = loaded.config.datasets["Iris"]!!
      assertEquals(2, ds.fields.size)
      assertEquals("sepal_length", ds.fields[0].name)
      assertEquals("species", ds.fields[1].name)
    }
  }
}
