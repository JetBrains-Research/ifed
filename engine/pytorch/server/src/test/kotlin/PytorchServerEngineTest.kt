package org.jetbrains.ifed.engine.pytorch.server

import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.common.safetensors.SafetensorsInspector
import org.jetbrains.ifed.engine.api.server.AggregateEngineContext
import org.jetbrains.ifed.engine.api.server.FinalizeEngineContext
import org.jetbrains.ifed.engine.api.server.InitEngineContext
import org.jetbrains.ifed.engine.api.server.PrepareEngineContext
import org.jetbrains.ifed.engine.pytorch.common.StateZip
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PytorchServerEngineTest {
  companion object {
    val venvDir: Path = Path.of(requireNotNull(System.getProperty("pytorch.test.venv")))

    @JvmStatic
    @BeforeAll
    fun setup() = runTest {
      // Probe the test venv to obtain the libpython path and pass it explicitly.
      // Required on macOS where the bridge dylib is built without baked-in libpython
      // linkage (-undefined dynamic_lookup). See PytorchServerBridgeTest for details.
      val runtime = PytorchServerRuntimeProbe.probe(venvDir)
      PytorchServerBridge.setup(libpythonPath = runtime.libpython.toString())
    }
  }

  private fun engine() = PytorchServerEngine(venvDir)

  private fun createMinimalPtplan(planDir: Path, serverPyContent: String): Path {
    val planPath = planDir.resolve("plan.pt")
    ZipOutputStream(Files.newOutputStream(planPath)).use { zos ->
      zos.putNextEntry(ZipEntry("server.py"))
      zos.write(serverPyContent.toByteArray())
      zos.closeEntry()
      zos.putNextEntry(ZipEntry("ifed.py"))
      zos.write("# stub\n".toByteArray())
      zos.closeEntry()
    }
    return planPath
  }

  private fun assertContainsSafeTensors(zipPath: Path) {
    StateZip.unzipState(zipPath.toString()).use { stateDir ->
      val tensorsFile = Path.of(stateDir.path, "tensors.safetensors")
      assertTrue(Files.exists(tensorsFile), "State ZIP should contain tensors.safetensors")
      val headers = SafetensorsInspector.readHeader(tensorsFile)
      assertTrue(headers.isNotEmpty(), "Safetensors file should have at least one tensor")
      for (h in headers) {
        assertTrue(h.shape.isNotEmpty(), "Tensor '${h.name}' should have non-empty shape")
        assertTrue(h.dataEnd > h.dataStart, "Tensor '${h.name}' should have positive byte size")
      }
    }
  }

  private fun readTensorNames(zipPath: Path): List<String> {
    StateZip.unzipState(zipPath.toString()).use { stateDir ->
      val tensorsFile = Path.of(stateDir.path, "tensors.safetensors")
      return SafetensorsInspector.readHeader(tensorsFile).map { it.name }
    }
  }

  private fun assertNoNanInf(zipPath: Path) {
    StateZip.unzipState(zipPath.toString()).use { stateDir ->
      val tensorsFile = Path.of(stateDir.path, "tensors.safetensors")
      val stats = SafetensorsInspector.readStats(tensorsFile)
      for (s in stats) {
        assertEquals(0, s.nanCount, "Tensor '${s.name}' should have no NaN values")
        assertEquals(0, s.infCount, "Tensor '${s.name}' should have no Inf values")
      }
    }
  }

  private val minimalPlanPy = """
import torch
import torch.nn as nn

class TinyModel(nn.Module):
    def __init__(self):
        super().__init__()
        self.fc = nn.Linear(2, 1)
    def forward(self, x): return self.fc(x)

train_config = {"optimizer": {"type": "SGD", "lr": 0.01}, "local_epochs": 1, "batch_size": 1, "datasets": {}}

def init():
    state = dict(TinyModel().state_dict())
    state["round"] = 0
    return state

def prepare(server_state):
    agent_state = {k: v for k, v in server_state.items() if isinstance(v, torch.Tensor)}
    inter_state = {k: v for k, v in server_state.items() if not isinstance(v, torch.Tensor)}
    return agent_state, inter_state

def aggregate(agent_states):
    avg = {}
    for key in agent_states[0]:
        if isinstance(agent_states[0][key], torch.Tensor):
            stacked = torch.stack([s[key] for s in agent_states])
            avg[key] = stacked.mean(dim=0)
    return avg

def finalize(aggr_state, inter_state):
    state = dict(aggr_state)
    state["round"] = inter_state.get("round", 0) + 1
    return state
""".trimIndent()

  @Test
  fun `init creates server state zip with tensors`(@TempDir tempDir: Path) = runTest {
    val engine = engine()
    val planPath = createMinimalPtplan(tempDir, minimalPlanPy)
    val serverStatePath = tempDir.resolve("server.state")

    engine.init(
      InitEngineContext(
        planPath = planPath.toString(),
        serverStatePath = serverStatePath.toString(),
      )
    )

    assertTrue(Files.isRegularFile(serverStatePath), "server state should be a zip file")
    assertContainsSafeTensors(serverStatePath)

    val names = readTensorNames(serverStatePath)
    assertTrue(names.contains("fc.weight"), "Init state should contain fc.weight")
    assertTrue(names.contains("fc.bias"), "Init state should contain fc.bias")
    assertNoNanInf(serverStatePath)
  }

  @Test
  fun `full cycle init prepare aggregate finalize`(@TempDir tempDir: Path) = runTest {
    val engine = engine()
    val planPath = createMinimalPtplan(tempDir, minimalPlanPy)

    // init
    val serverStatePath = tempDir.resolve("server.state")
    engine.init(
      InitEngineContext(
        planPath = planPath.toString(),
        serverStatePath = serverStatePath.toString(),
      )
    )
    assertTrue(Files.isRegularFile(serverStatePath), "server state should exist after init")
    val initNames = readTensorNames(serverStatePath)

    // prepare
    val agentStatePath = tempDir.resolve("agent.state")
    val interStatePath = tempDir.resolve("inter.state")
    engine.prepare(
      PrepareEngineContext(
        planPath = planPath.toString(),
        serverStatePath = serverStatePath.toString(),
        agentStatePath = agentStatePath.toString(),
        interStatePath = interStatePath.toString(),
      )
    )
    assertTrue(Files.isRegularFile(agentStatePath), "agent state should exist after prepare")
    assertTrue(Files.isRegularFile(interStatePath), "inter state should exist after prepare")
    assertContainsSafeTensors(agentStatePath)

    // aggregate (single agent)
    val aggrStatePath = tempDir.resolve("aggr.state")
    engine.aggregate(
      AggregateEngineContext(
        planPath = planPath.toString(),
        agentStatePaths = listOf(agentStatePath.toString()),
        aggrStatePath = aggrStatePath.toString(),
      )
    )
    assertTrue(Files.isRegularFile(aggrStatePath), "aggr state should exist after aggregate")
    assertNoNanInf(aggrStatePath)

    // finalize
    val finalStatePath = tempDir.resolve("final.state")
    engine.finalize(
      FinalizeEngineContext(
        planPath = planPath.toString(),
        aggrStatePath = aggrStatePath.toString(),
        interStatePath = interStatePath.toString(),
        serverStatePath = finalStatePath.toString(),
      )
    )
    assertTrue(Files.isRegularFile(finalStatePath), "final state should exist after finalize")
    assertContainsSafeTensors(finalStatePath)
    assertNoNanInf(finalStatePath)

    // Verify model structure preserved across round-trip
    val finalNames = readTensorNames(finalStatePath)
    assertEquals(initNames.sorted(), finalNames.sorted(), "Tensor names should be preserved across init->finalize")
  }
}
