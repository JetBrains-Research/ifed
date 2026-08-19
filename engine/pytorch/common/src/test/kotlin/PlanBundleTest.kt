package org.jetbrains.ifed.engine.pytorch.common

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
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
    val callbacks = tempDir.resolve("callbacks.pkl").also { it.writeText("# pickled callbacks") }
    val codec = tempDir.resolve("state_codec.pt").also { it.writeText("# codec") }

    val bundle = PytorchServerPlanBundle(listOf(callbacks, codec))
    val zipPath = tempDir.resolve("server_plan.zip")
    bundle.save(zipPath)

    PytorchServerPlanBundle.load(zipPath).use { loaded ->
      val out = loaded.serverDir.resolve("callbacks.pkl")
      assertTrue(out.toFile().exists())
      assertEquals("# pickled callbacks", out.toFile().readText())
      assertEquals("# codec", loaded.serverDir.resolve("state_codec.pt").readText())
    }
  }

  @Test
  fun `server plan bundle without callbacks fails to load`(@TempDir tempDir: Path) = runTest {
    val codec = tempDir.resolve("state_codec.pt").also { it.writeText("# codec") }

    val zipPath = tempDir.resolve("server_plan.zip")
    PytorchServerPlanBundle(listOf(codec)).save(zipPath)

    val ex = assertFailsWith<IllegalStateException> { PytorchServerPlanBundle.load(zipPath) }
    assertTrue(ex.message!!.contains("callbacks.pkl"), "error must name the missing bundle: ${ex.message}")
  }

  @Test
  fun `server plan bundle ships every compiler artifact`(@TempDir tempDir: Path) = runTest {
    val callbacks = tempDir.resolve("callbacks.pkl").also { it.writeText("# callbacks") }
    val codec = tempDir.resolve("state_codec.pt").also { it.writeText("# codec") }

    val bundle = PytorchServerPlanBundle(listOf(callbacks, codec))
    val zipPath = tempDir.resolve("server_plan.zip")
    bundle.save(zipPath)

    PytorchServerPlanBundle.load(zipPath).use { loaded ->
      assertEquals("# callbacks", loaded.serverDir.resolve("callbacks.pkl").readText())
      assertEquals("# codec", loaded.serverDir.resolve("state_codec.pt").readText())
    }
  }

  @Test
  fun `server plan bundle refuses a directory`(@TempDir tempDir: Path) = runTest {
    val callbacks = tempDir.resolve("callbacks.pkl").also { it.writeText("# callbacks") }
    val pkg = tempDir.resolve("some_pkg").also { it.createDirectories() }

    val error = assertFailsWith<IllegalArgumentException> {
      PytorchServerPlanBundle(listOf(callbacks, pkg)).save(tempDir.resolve("server_plan.zip"))
    }
    assertTrue(error.message!!.contains("flat"), error.message)
  }

  @Test
  fun `serverDir before load throws`(@TempDir tempDir: Path) {
    val callbacks = tempDir.resolve("callbacks.pkl").also { it.writeText("# callbacks") }
    val bundle = PytorchServerPlanBundle(listOf(callbacks))
    assertFailsWith<IllegalStateException> { bundle.serverDir }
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
