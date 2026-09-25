package org.jetbrains.ifed.engine.pytorch.server

import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.common.pyruntime.PythonRuntimeProbe
import org.jetbrains.ifed.engine.api.server.AggregateEngineContext
import org.jetbrains.ifed.engine.api.server.FinalizeEngineContext
import org.jetbrains.ifed.engine.api.server.InitEngineContext
import org.jetbrains.ifed.engine.api.server.PrepareEngineContext
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.assertFailsWith
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@Tag("pytorch")
class PytorchServerEngineTest {
  companion object {
    val venvDir: Path = Path.of(requireNotNull(System.getProperty("pytorch.test.venv")))

    @JvmStatic
    @BeforeAll
    fun setup() = runTest {
      // Probe the test venv to obtain the libpython path and pass it explicitly.
      // Required on macOS where the bridge dylib is built without baked-in libpython
      // linkage (-undefined dynamic_lookup). See PytorchServerBridgeTest for details.
      val runtime = PythonRuntimeProbe.probe(venvDir)
      PytorchServerBridge.pythonHome = runtime.basePrefix.toString()
      PytorchServerBridge.setup(libpythonPath = runtime.libpython.toString())
    }
  }

  private fun engine() = PytorchServerEngine(venvDir)

  private fun createMinimalAgentPlan(planDir: Path): Path {
    val modelPt = planDir.resolve("model.pt")
    val makeScript = planDir.resolve("_make_model.py")
    makeScript.toFile().writeText("""
      import torch
      import torch.nn as nn

      class TinyModel(nn.Module):
          def __init__(self):
              super().__init__()
              self.fc = nn.Linear(2, 1)
          def forward(self, x):
              return self.fc(x)

      torch.jit.save(torch.jit.script(TinyModel()), "${modelPt.toAbsolutePath()}")
    """.trimIndent())
    val python = venvDir.resolve("bin/python").toString()
    val proc = ProcessBuilder(python, makeScript.toString()).redirectErrorStream(true).start()
    val out = proc.inputStream.bufferedReader().readText()
    val exit = proc.waitFor()
    check(exit == 0) { "model.pt creation failed (exit=$exit): $out" }

    val agentPlanPath = planDir.resolve("agent.plan")
    ZipOutputStream(Files.newOutputStream(agentPlanPath)).use { zos ->
      zos.putNextEntry(ZipEntry("model.pt"))
      Files.newInputStream(modelPt).use { it.copyTo(zos) }
      zos.closeEntry()
    }
    return agentPlanPath
  }

  private data class StateContents(
    val tensorNames: List<String>,
    val nanCounts: Map<String, Long>,
    val infCounts: Map<String, Long>,
  )

  private fun readStateContents(statePath: Path, tmpDir: Path): StateContents {
    val script = """
import sys
import json
import torch

state_path = sys.argv[1]


def _load(path):
    from ifed.phases import load_state
    return load_state(path)


loaded = _load(state_path)
params = {}
for field in loaded:
    if isinstance(field, dict) and field:
        first = next(iter(field.values()))
        if isinstance(first, torch.Tensor):
            params = field
            break

names = sorted(params.keys())
nan_counts = {}
inf_counts = {}
for name in names:
    t = params[name].detach().cpu().contiguous()
    nan_counts[name] = int(torch.isnan(t).sum().item()) if t.is_floating_point() else 0
    inf_counts[name] = int(torch.isinf(t).sum().item()) if t.is_floating_point() else 0

print(json.dumps({
    "names": names,
    "nan_counts": nan_counts,
    "inf_counts": inf_counts,
}))
"""
    val scriptFile = tmpDir.resolve("server_read_${System.nanoTime()}.py").toFile()
    scriptFile.parentFile.mkdirs()
    scriptFile.writeText(script)
    val python = venvDir.resolve("bin/python").toString()
    val proc = ProcessBuilder(python, scriptFile.absolutePath, statePath.toString())
      .redirectErrorStream(true)
      .start()
    val output = proc.inputStream.bufferedReader().readText()
    val exit = proc.waitFor()
    check(exit == 0) { "readStateContents failed (exit $exit): $output" }
    scriptFile.delete()
    val mapper = com.fasterxml.jackson.module.kotlin.jacksonObjectMapper()
    val parsed: Map<String, Any?> = mapper.readValue(
      output.lines().last { it.startsWith("{") },
      mapper.typeFactory.constructMapType(Map::class.java, String::class.java, Any::class.java),
    )
    @Suppress("UNCHECKED_CAST")
    val names = parsed["names"] as List<String>
    @Suppress("UNCHECKED_CAST")
    val nanCounts = (parsed["nan_counts"] as Map<String, Any?>)
      .mapValues { (it.value as Number).toLong() }
    @Suppress("UNCHECKED_CAST")
    val infCounts = (parsed["inf_counts"] as Map<String, Any?>)
      .mapValues { (it.value as Number).toLong() }
    return StateContents(names, nanCounts, infCounts)
  }

  private fun assertContainsParams(statePath: Path, tmpDir: Path) {
    val contents = readStateContents(statePath, tmpDir)
    assertTrue(contents.tensorNames.isNotEmpty(), "State should contain at least one tensor")
  }

  private fun assertNoNanInf(statePath: Path, tmpDir: Path) {
    val contents = readStateContents(statePath, tmpDir)
    for (name in contents.tensorNames) {
      assertEquals(0L, contents.nanCounts[name], "Tensor '$name' should have no NaN values")
      assertEquals(0L, contents.infCounts[name], "Tensor '$name' should have no Inf values")
    }
  }

  private val minimalPlanPy = """
import torch
import torch.nn as nn
from typing import Dict, NamedTuple, Optional
from ifed import Dataset, Float, FederatedModel, Flow, Optimizer, load_params, dump_params

class AgentState(NamedTuple):
    params: Dict[str, torch.Tensor]
    metrics: Dict[str, float]

class AggrState(NamedTuple):
    params: Dict[str, torch.Tensor]
    metrics: Dict[str, float]

class ServerState(NamedTuple):
    model_params: Optional[Dict[str, torch.Tensor]]
    round: int

class InterState(NamedTuple):
    round: int

class Stub(Dataset):
    x = Float()

class TinyModel(FederatedModel):
    def __init__(self):
        super().__init__(flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.01), local_epochs=1), batch_size=1)
        self.fc = nn.Linear(2, 1)

    def source(self, stub: Stub) -> Dict[str, torch.Tensor]:
        return stub.tensors()

    def forward(self, data: Dict[str, torch.Tensor]) -> torch.Tensor:
        return self.fc(data['x'].unsqueeze(-1))

    def loss(self, output: torch.Tensor, data: Dict[str, torch.Tensor]) -> torch.Tensor:
        return output.sum()

    def load(self, state: AgentState) -> None:
        load_params(state.params)

    def dump(self) -> AgentState:
        return AgentState(params=dump_params(), metrics={"_": 0.0})

def init() -> ServerState:
    return ServerState(model_params=dict(TinyModel().state_dict()), round=0)

def prepare(server_state: ServerState):
    params = server_state.model_params
    return AgentState(params=dict(params), metrics={}), InterState(round=server_state.round)

def aggregate(agent_states: list[AgentState]) -> AggrState:
    return AggrState(
        params={k: torch.stack([s.params[k] for s in agent_states]).mean(0) for k in agent_states[0].params},
        metrics={},
    )

def finalize(aggr_state: AggrState, inter_state: InterState) -> ServerState:
    return ServerState(model_params=dict(aggr_state.params), round=inter_state.round + 1)
""".trimIndent()

  @Test
  fun `compiled init state has no model tensors and the server refuses init`(@TempDir tempDir: Path) = runTest {
    val engine = engine()
    val plan = CompiledPlan.compile(venvDir, tempDir, mapOf("plan.py" to minimalPlanPy))
    val serverStatePath = tempDir.resolve("server.state")
    CompiledPlan.seedServerState(plan, serverStatePath)

    val ex = assertFailsWith<RuntimeException> {
      engine.init(
        InitEngineContext(
          planPath = plan.planZip.toString(),
          serverStatePath = tempDir.resolve("unused.state").toString(),
          agentPlanPath = createMinimalAgentPlan(tempDir).toString(),
          taskId = "",
        )
      )
    }
    assertTrue(
      ex.message?.contains("does not compute initial state") == true,
      "expected the server to refuse init, got: ${ex.message}",
    )
    assertTrue(Files.isRegularFile(serverStatePath), "server state should be a regular file")
    val names = readStateContents(serverStatePath, tempDir).tensorNames
    assertTrue(names.isNotEmpty(), "compiled init state should carry the params init() seeded")
  }

  @Test
  fun `full cycle prepare aggregate finalize`(@TempDir tempDir: Path) = runTest {
    val engine = engine()
    val plan = CompiledPlan.compile(venvDir, tempDir, mapOf("plan.py" to minimalPlanPy))
    val planPath = plan.planZip

    val serverStatePath = tempDir.resolve("server.state")
    CompiledPlan.seedServerState(plan, serverStatePath)
    assertTrue(Files.isRegularFile(serverStatePath), "server state should exist")

    val agentStatePath = tempDir.resolve("agent.state")
    val interStatePath = tempDir.resolve("inter.state")
    engine.prepare(
      PrepareEngineContext(
        planPath = planPath.toString(),
        serverStatePath = serverStatePath.toString(),
        agentStatePath = agentStatePath.toString(),
        interStatePath = interStatePath.toString(),
        taskId = "",
      )
    )
    assertTrue(Files.isRegularFile(agentStatePath), "agent state should exist after prepare")
    assertTrue(Files.isRegularFile(interStatePath), "inter state should exist after prepare")
    assertContainsParams(agentStatePath, tempDir)

    val contributionPath = CompiledPlan.echoAgentParameters(venvDir, agentStatePath)
    val aggrStatePath = tempDir.resolve("aggr.state")
    engine.aggregate(
      AggregateEngineContext(
        planPath = planPath.toString(),
        agentStatePaths = listOf(contributionPath.toString()),
        aggrStatePath = aggrStatePath.toString(),
        taskId = "",
      )
    )
    assertTrue(Files.isRegularFile(aggrStatePath), "aggr state should exist after aggregate")
    assertNoNanInf(aggrStatePath, tempDir)

    val finalStatePath = tempDir.resolve("final.state")
    engine.finalize(
      FinalizeEngineContext(
        planPath = planPath.toString(),
        aggrStatePath = aggrStatePath.toString(),
        interStatePath = interStatePath.toString(),
        serverStatePath = finalStatePath.toString(),
        taskId = "",
      )
    )
    assertTrue(Files.isRegularFile(finalStatePath), "final state should exist after finalize")
    assertContainsParams(finalStatePath, tempDir)
    assertNoNanInf(finalStatePath, tempDir)
  }

  @Test
  fun `multi-file plan with no server dot py runs full cycle`(@TempDir tempDir: Path) = runTest {
    val engine = engine()
    // State NamedTuples live in state_types.py; callbacks import from it.
    val stateTypesPy = """
import torch
from typing import Dict, NamedTuple, Optional

class AgentState(NamedTuple):
    params: Dict[str, torch.Tensor]
    metrics: Dict[str, float]

class AggrState(NamedTuple):
    params: Dict[str, torch.Tensor]
    metrics: Dict[str, float]

class ServerState(NamedTuple):
    model_params: Optional[Dict[str, torch.Tensor]]
    round: int

class InterState(NamedTuple):
    round: int
""".trimIndent()

    val callbacksPy = """
import torch
import torch.nn as nn
from typing import Dict
from state_types import AgentState, AggrState, ServerState, InterState
from ifed import Dataset, Float, FederatedModel, Flow, Optimizer, load_params, dump_params

class Stub(Dataset):
    x = Float()

class TinyModel(FederatedModel):
    def __init__(self):
        super().__init__(flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.01), local_epochs=1), batch_size=1)
        self.fc = nn.Linear(2, 1)

    def source(self, stub: Stub) -> Dict[str, torch.Tensor]:
        return stub.tensors()

    def forward(self, data: Dict[str, torch.Tensor]) -> torch.Tensor:
        return self.fc(data['x'].unsqueeze(-1))

    def loss(self, output: torch.Tensor, data: Dict[str, torch.Tensor]) -> torch.Tensor:
        return output.sum()

    def load(self, state: AgentState) -> None:
        load_params(state.params)

    def dump(self) -> AgentState:
        return AgentState(params=dump_params(), metrics={"_": 0.0})

def init() -> ServerState:
    return ServerState(model_params=dict(TinyModel().state_dict()), round=0)

def prepare(server_state: ServerState):
    params = server_state.model_params
    return AgentState(params=dict(params), metrics={}), InterState(round=server_state.round)

def aggregate(agent_states: list[AgentState]) -> AggrState:
    return AggrState(
        params={k: torch.stack([s.params[k] for s in agent_states]).mean(0) for k in agent_states[0].params},
        metrics={},
    )

def finalize(aggr_state: AggrState, inter_state: InterState) -> ServerState:
    return ServerState(model_params=dict(aggr_state.params), round=inter_state.round + 1)
""".trimIndent()

    val plan = CompiledPlan.compile(
      venvDir, tempDir,
      mapOf("state_types.py" to stateTypesPy, "callbacks.py" to callbacksPy),
    )
    val planPath = plan.planZip

    val serverStatePath = tempDir.resolve("server.state")
    CompiledPlan.seedServerState(plan, serverStatePath)
    assertTrue(Files.isRegularFile(serverStatePath), "server state should exist")
    assertTrue(
      readStateContents(serverStatePath, tempDir).tensorNames.isNotEmpty(),
      "compiled init state should carry the params init() seeded",
    )

    val agentStatePath = tempDir.resolve("agent.state")
    val interStatePath = tempDir.resolve("inter.state")
    engine.prepare(PrepareEngineContext(planPath = planPath.toString(), serverStatePath = serverStatePath.toString(), agentStatePath = agentStatePath.toString(), interStatePath = interStatePath.toString(), taskId = ""))
    assertTrue(Files.isRegularFile(agentStatePath), "agent state should exist after prepare")
    assertTrue(Files.isRegularFile(interStatePath), "inter state should exist after prepare")
    assertContainsParams(agentStatePath, tempDir)

    val contributionPath = CompiledPlan.echoAgentParameters(venvDir, agentStatePath)
    val aggrStatePath = tempDir.resolve("aggr.state")
    engine.aggregate(AggregateEngineContext(planPath = planPath.toString(), agentStatePaths = listOf(contributionPath.toString()), aggrStatePath = aggrStatePath.toString(), taskId = ""))
    assertTrue(Files.isRegularFile(aggrStatePath), "aggr state should exist after aggregate")
    assertNoNanInf(aggrStatePath, tempDir)

    val finalStatePath = tempDir.resolve("final.state")
    engine.finalize(FinalizeEngineContext(planPath = planPath.toString(), aggrStatePath = aggrStatePath.toString(), interStatePath = interStatePath.toString(), serverStatePath = finalStatePath.toString(), taskId = ""))
    assertTrue(Files.isRegularFile(finalStatePath), "final state should exist after finalize")
    assertContainsParams(finalStatePath, tempDir)
    assertNoNanInf(finalStatePath, tempDir)
  }

  @Test
  fun `duplicate public symbol across plan files fails compilation`(@TempDir tempDir: Path) = runTest {
    // The server plan is a compiled callbacks bundle, so a duplicate can only surface at compile time.
    val filePy = """
import torch
from typing import Dict, NamedTuple

class ServerState(NamedTuple):
    model_params: Dict[str, torch.Tensor]
    round: int

class AgentState(NamedTuple):
    params: Dict[str, torch.Tensor]
    metrics: Dict[str, float]

class AggrState(NamedTuple):
    params: Dict[str, torch.Tensor]
    metrics: Dict[str, float]

class InterState(NamedTuple):
    round: int

import torch.nn as nn
from ifed import FederatedModel, Flow, Optimizer, load_params, dump_params

class TinyModel(FederatedModel):
    def __init__(self):
        super().__init__(flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.01), local_epochs=1), batch_size=1)
        self.fc = nn.Linear(2, 1)
    def source(self):
        pass
    def forward(self, data):
        return self.fc(data['x'].unsqueeze(-1))
    def loss(self, output, data):
        return output.sum()
    def load(self, state):
        load_params(state.params)
    def dump(self):
        return AgentState(params=dump_params(), metrics={"_": 0.0})

def init() -> ServerState:
    return ServerState(model_params={}, round=0)

def prepare(server_state: ServerState):
    return AgentState(params=dict(server_state.model_params), metrics={}), InterState(round=server_state.round)

def aggregate(agent_states: list[AgentState]) -> AggrState:
    return AggrState(params={k: torch.stack([s.params[k] for s in agent_states]).mean(0) for k in agent_states[0].params}, metrics={})

def finalize(aggr_state: AggrState, inter_state: InterState) -> ServerState:
    return ServerState(model_params=dict(aggr_state.params), round=inter_state.round + 1)
""".trimIndent()

    // zzz_extra.py redefines `prepare` — must trigger the duplicate guard.
    val extraPy = """
def prepare(server_state):
    return {}, {}
""".trimIndent()

    val ex = assertFailsWith<IllegalStateException> {
      CompiledPlan.compile(
        venvDir, tempDir,
        mapOf("aaa_base.py" to filePy, "zzz_extra.py" to extraPy),
      )
    }
    assertTrue(ex.message?.contains("Conflicting") == true, "expected conflict error, got: ${ex.message}")
  }
}
