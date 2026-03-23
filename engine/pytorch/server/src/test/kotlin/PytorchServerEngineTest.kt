package org.jetbrains.ifed.engine.pytorch.server

import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.engine.api.server.AggregateEngineContext
import org.jetbrains.ifed.engine.api.server.FinalizeEngineContext
import org.jetbrains.ifed.engine.api.server.InitEngineContext
import org.jetbrains.ifed.engine.api.server.PrepareEngineContext
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.test.assertTrue

class PytorchServerEngineTest {
  companion object {
    val venvDir: Path = Path.of(requireNotNull(System.getProperty("pytorch.test.venv")))

    @JvmStatic
    @BeforeAll
    fun setup() = runTest {
      PytorchServerBridge.setup()
    }
  }

  private fun engine() = PytorchServerEngine(venvDir)

  private fun createMinimalPtplan(planDir: Path, serverPyContent: String): Path {
    val planPath = planDir.resolve("plan.pt")
    ZipOutputStream(Files.newOutputStream(planPath)).use { zos ->
      zos.putNextEntry(ZipEntry("server.py"))
      zos.write(serverPyContent.toByteArray())
      zos.closeEntry()
    }
    return planPath
  }

  private fun assertContainsSafeTensors(zipPath: Path) {
    val entryName = "tensors.safetensors"
    ZipFile(zipPath.toFile()).use { zip ->
      assertTrue(
        zip.getEntry(entryName) != null,
        "Zip $zipPath should contain '$entryName'",
      )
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

train_config = {"optimizer": {"type": "SGD", "lr": 0.01}, "loss": "MSELoss", "local_epochs": 1, "batch_size": 1, "datasets": {}}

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
  }
}
