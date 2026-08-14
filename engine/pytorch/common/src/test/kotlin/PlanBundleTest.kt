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
  fun `server plan bundle ships sibling files and package directories`(@TempDir tempDir: Path) = runTest {
    val callbacks = tempDir.resolve("callbacks.pkl").also { it.writeText("# pickled callbacks") }
    val agentPy = tempDir.resolve("agent.py").also { it.writeText("# agent") }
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

    val bundle = PytorchServerPlanBundle(listOf(callbacks, agentPy, pkg, egg))
    val zipPath = tempDir.resolve("server_plan.zip")
    bundle.save(zipPath)

    val scratch = tempDir.resolve("scratch").also { it.createDirectories() }
    PytorchServerPlanBundle.load(zipPath, scratch).use { loaded ->
      assertEquals("# pickled callbacks", loaded.serverDir.resolve("callbacks.pkl").toFile().readText())
      assertTrue(scratch.resolve("agent.py").toFile().exists())
      assertTrue(scratch.resolve("trigger_data/__init__.py").toFile().exists())
      assertEquals("X = 1", scratch.resolve("trigger_data/__init__.py").toFile().readText())
      assertTrue(!scratch.resolve("trigger_data/__pycache__/junk.pyc").toFile().exists(), "pycache must be skipped")
      assertTrue(!scratch.resolve("trigger_data/trigger_data.egg-info/PKG-INFO").toFile().exists(), "nested egg-info must be skipped")
      assertTrue(!scratch.resolve("trigger_data.egg-info/PKG-INFO").toFile().exists(), "top-level egg-info must be skipped")
    }
  }

  @Test
  fun `server plan bundle ships every compiler artifact and skips stale bytecode`(@TempDir tempDir: Path) = runTest {
    val callbacks = tempDir.resolve("callbacks.pkl").also { it.writeText("# callbacks") }
    val codec = tempDir.resolve("state_codec.pt").also { it.writeText("# codec") }
    val stale = tempDir.resolve("callbacks.pyc").also { it.writeText("# stale bytecode") }

    val bundle = PytorchServerPlanBundle(listOf(callbacks, codec, stale))
    val zipPath = tempDir.resolve("server_plan.zip")
    bundle.save(zipPath)

    PytorchServerPlanBundle.load(zipPath).use { loaded ->
      assertEquals("# callbacks", loaded.serverDir.resolve("callbacks.pkl").readText())
      assertEquals("# codec", loaded.serverDir.resolve("state_codec.pt").readText())
      assertTrue(!loaded.serverDir.resolve("callbacks.pyc").toFile().exists(), "pyc must be skipped")
    }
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
