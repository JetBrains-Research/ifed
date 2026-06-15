package org.jetbrains.ifed.engine.pytorch.common

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PlanBundleTest {

  @Test
  fun `agent plan bundle round-trips without builders`(@TempDir tempDir: Path) = runTest {
    val modelPt = tempDir.resolve("model.pt").also { it.writeText("fake model") }
    val config = FederateConfigJson(modelClass = "Test")

    val bundle = PytorchAgentPlanBundle(modelPt, config)
    val zipPath = tempDir.resolve("agent_plan.pt")
    bundle.save(zipPath)

    PytorchAgentPlanBundle.load(zipPath).use { loaded ->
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
  fun `agent plan bundle round-trips with datasets`(@TempDir tempDir: Path) = runTest {
    val modelPt = tempDir.resolve("model.pt").also { it.writeText("fake model") }
    val config = FederateConfigJson(
      modelClass = "IrisNet",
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
      val ds = loaded.config.datasets["Iris"]!!
      assertEquals(2, ds.fields.size)
      assertEquals("sepal_length", ds.fields[0].name)
      assertEquals("species", ds.fields[1].name)
    }
  }
}
