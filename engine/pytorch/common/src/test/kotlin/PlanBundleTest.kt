package org.jetbrains.ifed.engine.pytorch.common

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.createDirectories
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
  fun `server plan bundle ships sibling files and package directories`(@TempDir tempDir: Path) = runTest {
    val serverPy = tempDir.resolve("server.py").also { it.writeText("from trigger_data import X") }
    val agentPy = tempDir.resolve("agent.py").also { it.writeText("# agent") }
    val pyproject = tempDir.resolve("pyproject.toml").also { it.writeText("[project]\nname = \"test\"\n") }
    val pkg = tempDir.resolve("trigger_data").also { it.createDirectories() }
    pkg.resolve("__init__.py").writeText("X = 1")
    pkg.resolve("__pycache__").createDirectories()
    pkg.resolve("__pycache__/junk.pyc").writeText("noise")
    // nested .egg-info inside a shipped package must be excluded at any depth
    pkg.resolve("trigger_data.egg-info").createDirectories()
    pkg.resolve("trigger_data.egg-info/PKG-INFO").writeText("meta")
    // a top-level .egg-info sibling dir must be excluded too
    val egg = tempDir.resolve("trigger_data.egg-info").also { it.createDirectories() }
    egg.resolve("PKG-INFO").writeText("meta")

    val bundle = PytorchServerPlanBundle(serverPy, siblingPaths = listOf(agentPy, pkg, egg), pyprojectPath = pyproject)
    val zipPath = tempDir.resolve("server_plan.zip")
    bundle.save(zipPath)

    val scratch = tempDir.resolve("scratch").also { it.createDirectories() }
    PytorchServerPlanBundle.load(zipPath, scratch).use { loaded ->
      assertEquals("from trigger_data import X", loaded.serverPyPath.toFile().readText())
      assertTrue(scratch.resolve("agent.py").toFile().exists())
      assertTrue(scratch.resolve("trigger_data/__init__.py").toFile().exists())
      assertEquals("X = 1", scratch.resolve("trigger_data/__init__.py").toFile().readText())
      assertTrue(!scratch.resolve("trigger_data/__pycache__/junk.pyc").toFile().exists(), "pycache must be skipped")
      assertTrue(!scratch.resolve("trigger_data/trigger_data.egg-info/PKG-INFO").toFile().exists(), "nested egg-info must be skipped")
      assertTrue(!scratch.resolve("trigger_data.egg-info/PKG-INFO").toFile().exists(), "top-level egg-info must be skipped")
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
