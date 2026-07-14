package org.jetbrains.ifed.engine.pytorch.common

import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.common.serialize.jsonMapper
import org.jetbrains.ifed.common.std.Zip
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.zip.ZipFile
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
    val configJson = tempDir.resolve("config.json").also {
      it.writeText(
        """
        {
          "contract_major": 1,
          "flow": { "kind": "collect" },
          "batch_size": 4,
          "datasets": {},
          "model_class": "Test"
        }
        """.trimIndent()
      )
    }

    val bundle = PytorchAgentPlanBundle(modelPt, configJson)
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

    val bundle = PytorchServerPlanBundle(listOf(serverPy), pyprojectPath = pyproject)
    val zipPath = tempDir.resolve("server_plan.zip")
    bundle.save(zipPath)

    PytorchServerPlanBundle.load(zipPath).use { loaded ->
      val out = loaded.serverDir.resolve("server.py")
      assertTrue(out.toFile().exists())
      assertEquals("# server code", out.toFile().readText())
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

    val bundle = PytorchServerPlanBundle(listOf(serverPy, agentPy, pkg, egg), pyprojectPath = pyproject)
    val zipPath = tempDir.resolve("server_plan.zip")
    bundle.save(zipPath)

    val scratch = tempDir.resolve("scratch").also { it.createDirectories() }
    PytorchServerPlanBundle.load(zipPath, scratch).use { loaded ->
      assertEquals("from trigger_data import X", loaded.serverDir.resolve("server.py").toFile().readText())
      assertTrue(scratch.resolve("agent.py").toFile().exists())
      assertTrue(scratch.resolve("trigger_data/__init__.py").toFile().exists())
      assertEquals("X = 1", scratch.resolve("trigger_data/__init__.py").toFile().readText())
      assertTrue(!scratch.resolve("trigger_data/__pycache__/junk.pyc").toFile().exists(), "pycache must be skipped")
      assertTrue(!scratch.resolve("trigger_data/trigger_data.egg-info/PKG-INFO").toFile().exists(), "nested egg-info must be skipped")
      assertTrue(!scratch.resolve("trigger_data.egg-info/PKG-INFO").toFile().exists(), "top-level egg-info must be skipped")
    }
  }

  @Test
  fun `server plan bundle with no privileged entry round-trips all files`(@TempDir tempDir: Path) = runTest {
    val modelPy = tempDir.resolve("model.py").also { it.writeText("# model") }
    val callbacksPy = tempDir.resolve("callbacks.py").also { it.writeText("# callbacks") }
    val datasetsPy = tempDir.resolve("datasets.py").also { it.writeText("# datasets") }
    val pyproject = tempDir.resolve("pyproject.toml").also { it.writeText("[project]\nname = \"test\"\n") }

    val bundle = PytorchServerPlanBundle(listOf(modelPy, callbacksPy, datasetsPy), pyprojectPath = pyproject)
    val zipPath = tempDir.resolve("server_plan.zip")
    bundle.save(zipPath)

    PytorchServerPlanBundle.load(zipPath).use { loaded ->
      assertEquals("# model", loaded.serverDir.resolve("model.py").readText())
      assertEquals("# callbacks", loaded.serverDir.resolve("callbacks.py").readText())
      assertEquals("# datasets", loaded.serverDir.resolve("datasets.py").readText())
    }
  }

  @Test
  fun `serverDir before load throws`(@TempDir tempDir: Path) {
    val serverPy = tempDir.resolve("server.py").also { it.writeText("# code") }
    val pyproject = tempDir.resolve("pyproject.toml").also { it.writeText("[project]\nname = \"test\"\n") }
    val bundle = PytorchServerPlanBundle(listOf(serverPy), pyprojectPath = pyproject)
    assertFailsWith<IllegalStateException> { bundle.serverDir }
  }

  @Test
  fun `agent plan bundle round-trips with datasets`(@TempDir tempDir: Path) = runTest {
    val modelPt = tempDir.resolve("model.pt").also { it.writeText("fake model") }
    val configJson = tempDir.resolve("config.json").also {
      it.writeText(
        """
        {
          "contract_major": 1,
          "flow": { "kind": "collect" },
          "batch_size": 4,
          "datasets": {
            "Iris": {
              "fields": [
                { "name": "sepal_length", "type": "float32" },
                { "name": "species", "type": "int64" }
              ]
            }
          },
          "model_class": "IrisNet"
        }
        """.trimIndent()
      )
    }

    val bundle = PytorchAgentPlanBundle(modelPt, configJson)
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

  @Test
  fun `agent plan bundle missing model_pt fails load with classified error`(@TempDir tempDir: Path) = runTest {
    val configJson = tempDir.resolve("config.json").also { it.writeText("{}") }
    val zipPath = tempDir.resolve("agent_plan.pt")
    Zip.create(zipPath) {
      entry("config.json", configJson)
    }
    assertFailsWith<InvalidPytorchConfig> { PytorchAgentPlanBundle.load(zipPath) }
  }

  @Test
  fun `save writes exactly the required entry set`(@TempDir tempDir: Path) = runTest {
    val modelPt = tempDir.resolve("model.pt").also { it.writeText("fake model") }
    val configJson = tempDir.resolve("config.json").also { it.writeText("{}") }
    val zipPath = tempDir.resolve("agent_plan.pt")
    PytorchAgentPlanBundle(modelPt, configJson).save(zipPath)

    val names = mutableSetOf<String>()
    ZipFile(zipPath.toFile()).use { zip ->
      val entries = zip.entries()
      while (entries.hasMoreElements()) names.add(entries.nextElement().name)
    }
    assertEquals(setOf("config.json", "model.pt"), names)
  }

  @Test
  fun `bundle missing config_json is rejected`(@TempDir tempDir: Path) = runTest {
    val modelPt = tempDir.resolve("model.pt").also { it.writeText("fake model") }
    val zipPath = tempDir.resolve("agent_plan.pt")
    Zip.create(zipPath) {
      entry("model.pt", modelPt)
    }
    assertFailsWith<InvalidPytorchConfig> { PytorchAgentPlanBundle.load(zipPath) }
  }
}
