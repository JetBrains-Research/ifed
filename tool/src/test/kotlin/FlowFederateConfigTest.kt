package org.jetbrains.ifed.tool

import kotlinx.cli.ExperimentalCli
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Unit tests for Flow / FederateConfig and compile_plan validators. */
@OptIn(ExperimentalCli::class)
@Timeout(value = 3, unit = TimeUnit.MINUTES)
class FlowFederateConfigTest {

  @TempDir
  lateinit var tmpDir: Path

  private fun runPython(python: Path, scriptContent: String, extraFiles: Map<String, String> = emptyMap()): Pair<Int, String> =
    org.jetbrains.ifed.tool.runPython(python, scriptContent, tmpDir, extraFiles)

  private fun runPythonWithCompilePlan(python: Path, scriptContent: String): Pair<Int, String> =
    org.jetbrains.ifed.tool.runPythonWithCompilePlan(python, scriptContent, tmpDir, this)

  @Test
  fun `_validate_flow accepts Flow Train with optimizer and local_epochs=1`() {
    val taskDir = tmpDir.resolve("vf-train-opt-1")
    val python = scaffoldAndGetPython(taskDir)

    val (exitCode, output) = runPython(python, """
from ifed import _validate_flow, Flow, Optimizer
flow = Flow.Train(optimizer=Optimizer.Sgd(lr=0.01), local_epochs=1)
_validate_flow(flow)
print("PASS")
    """.trimIndent())

    assertEquals(0, exitCode, "Script failed:\n$output")
    assertContains(output, "PASS")
  }

  @Test
  fun `_validate_flow accepts Flow Train with optimizer and local_epochs=3`() {
    val taskDir = tmpDir.resolve("vf-train-opt-3")
    val python = scaffoldAndGetPython(taskDir)

    val (exitCode, output) = runPython(python, """
from ifed import _validate_flow, Flow, Optimizer
flow = Flow.Train(optimizer=Optimizer.Sgd(lr=0.01), local_epochs=3)
_validate_flow(flow)
print("PASS")
    """.trimIndent())

    assertEquals(0, exitCode, "Script failed:\n$output")
    assertContains(output, "PASS")
  }

  @Test
  fun `_validate_flow rejects Flow Train optimizer=None with local_epochs=2 (FedSGD multi-epoch)`() {
    val taskDir = tmpDir.resolve("vf-fedsgd-multi")
    val python = scaffoldAndGetPython(taskDir)

    val (exitCode, output) = runPython(python, """
from ifed import _validate_flow, Flow
try:
    _validate_flow(Flow.Train(optimizer=None, local_epochs=2))
    print("FAIL: expected ValueError")
except ValueError as e:
    print(f"PASS: {e}")
    """.trimIndent())

    assertEquals(0, exitCode, "Script failed:\n$output")
    assertContains(output, "PASS")
  }

  @Test
  fun `_validate_flow accepts Flow Train optimizer=None with local_epochs=1`() {
    val taskDir = tmpDir.resolve("vf-fedsgd-1")
    val python = scaffoldAndGetPython(taskDir)

    val (exitCode, output) = runPython(python, """
from ifed import _validate_flow, Flow
_validate_flow(Flow.Train(optimizer=None, local_epochs=1))
print("PASS")
    """.trimIndent())

    assertEquals(0, exitCode, "Script failed:\n$output")
    assertContains(output, "PASS")
  }

  @Test
  fun `Flow Evaluate has no local_epochs field (rejects unexpected kwarg)`() {
    val taskDir = tmpDir.resolve("vf-eval-no-le")
    val python = scaffoldAndGetPython(taskDir)

    val (exitCode, output) = runPython(python, """
from ifed import Flow
try:
    Flow.Evaluate(local_epochs=2)
    print("FAIL: expected TypeError")
except TypeError as e:
    print(f"PASS: {e}")
    """.trimIndent())

    assertEquals(0, exitCode, "Script failed:\n$output")
    assertContains(output, "PASS")
  }

  @Test
  fun `_validate_flow accepts Flow Evaluate`() {
    val taskDir = tmpDir.resolve("vf-eval-1")
    val python = scaffoldAndGetPython(taskDir)

    val (exitCode, output) = runPython(python, """
from ifed import _validate_flow, Flow
_validate_flow(Flow.Evaluate())
print("PASS")
    """.trimIndent())

    assertEquals(0, exitCode, "Script failed:\n$output")
    assertContains(output, "PASS")
  }

  @Test
  fun `_validate_agent_state_class accepts NamedTuple with params only`() {
    val taskDir = tmpDir.resolve("vas-params-only")
    val python = scaffoldAndGetPython(taskDir)

    val (exitCode, output) = runPython(python, """
import torch
from typing import Dict, NamedTuple
from ifed import _validate_agent_state_class

class AgentState(NamedTuple):
    params: Dict[str, torch.Tensor]

_validate_agent_state_class(AgentState)
print("PASS")
    """.trimIndent())

    assertEquals(0, exitCode, "Script failed:\n$output")
    assertContains(output, "PASS")
  }

  @Test
  fun `_validate_agent_state_class accepts NamedTuple with params and metrics`() {
    val taskDir = tmpDir.resolve("vas-params-metrics")
    val python = scaffoldAndGetPython(taskDir)

    val (exitCode, output) = runPython(python, """
import torch
from typing import Dict, NamedTuple
from ifed import _validate_agent_state_class

class AgentState(NamedTuple):
    params: Dict[str, torch.Tensor]
    metrics: Dict[str, float]

_validate_agent_state_class(AgentState)
print("PASS")
    """.trimIndent())

    assertEquals(0, exitCode, "Script failed:\n$output")
    assertContains(output, "PASS")
  }

  @Test
  fun `_validate_agent_state_class accepts PEP 585 dict annotation form`() {
    val taskDir = tmpDir.resolve("vas-pep585")
    val python = scaffoldAndGetPython(taskDir)

    val (exitCode, output) = runPython(python, """
import torch
from typing import NamedTuple
from ifed import _validate_agent_state_class

class AgentState(NamedTuple):
    params: dict[str, torch.Tensor]
    metrics: dict[str, float]

_validate_agent_state_class(AgentState)
print("PASS")
    """.trimIndent())

    assertEquals(0, exitCode, "Script failed:\n$output")
    assertContains(output, "PASS")
  }

  @Test
  fun `_validate_agent_state_class rejects a regular dataclass (not NamedTuple)`() {
    val taskDir = tmpDir.resolve("vas-dataclass")
    val python = scaffoldAndGetPython(taskDir)

    val (exitCode, output) = runPython(python, """
import torch
from dataclasses import dataclass
from typing import Dict
from ifed import _validate_agent_state_class

@dataclass
class NotANamedTuple:
    params: Dict[str, torch.Tensor]

try:
    _validate_agent_state_class(NotANamedTuple)
    print("FAIL: expected ValueError")
except ValueError as e:
    print(f"PASS: {e}")
    """.trimIndent())

    assertEquals(0, exitCode, "Script failed:\n$output")
    assertContains(output, "PASS")
  }

  @Test
  fun `_validate_agent_state_class accepts NamedTuple with arbitrary field names`() {
    val taskDir = tmpDir.resolve("vas-arbitrary-fields")
    val python = scaffoldAndGetPython(taskDir)

    val (exitCode, output) = runPython(python, """
import torch
from typing import Dict, NamedTuple
from ifed import _validate_agent_state_class

class CustomState(NamedTuple):
    weights: Dict[str, torch.Tensor]
    loss_history: list[float]

_validate_agent_state_class(CustomState)
print("PASS")
    """.trimIndent())

    assertEquals(0, exitCode, "Script failed:\n$output")
    assertContains(output, "PASS")
  }

  @Test
  fun `FederateConfig accepts flow=Flow Train`() {
    val taskDir = tmpDir.resolve("fc-train")
    val python = scaffoldAndGetPython(taskDir)

    val (exitCode, output) = runPython(python, """
from ifed import FederateConfig, Flow, Optimizer
cfg = FederateConfig(flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.01)))
assert isinstance(cfg.flow, Flow.Train)
print("PASS")
    """.trimIndent())

    assertEquals(0, exitCode, "Script failed:\n$output")
    assertContains(output, "PASS")
  }

  @Test
  fun `FederateConfig rejects optimizer= keyword (hard break)`() {
    val taskDir = tmpDir.resolve("fc-old-optimizer")
    val python = scaffoldAndGetPython(taskDir)

    val (exitCode, output) = runPython(python, """
from ifed import FederateConfig, Optimizer
try:
    cfg = FederateConfig(optimizer=Optimizer.Sgd(lr=0.01))
    print("FAIL: expected TypeError")
except TypeError as e:
    print(f"PASS: {e}")
    """.trimIndent())

    assertEquals(0, exitCode, "Script failed:\n$output")
    assertContains(output, "PASS")
  }

  @Test
  fun `FederateConfig _to_json emits flow block for Flow Train with optimizer`() {
    val taskDir = tmpDir.resolve("fc-json-train-opt")
    val python = scaffoldAndGetPython(taskDir)

    val (exitCode, output) = runPython(python, """
import json
from ifed import FederateConfig, Flow, Optimizer
cfg = FederateConfig(flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.01)))
result = cfg._to_json()
flow = result["flow"]
assert flow["kind"] == "train", f"Expected kind=train, got {flow['kind']}"
assert flow["optimizer"] is not None, "optimizer should not be null for Sgd"
assert flow["local_epochs"] == 1, f"local_epochs default must be 1; got {flow['local_epochs']}"
assert "optimizer" not in result, "top-level optimizer key must be absent"
assert "local_epochs" not in result, "top-level local_epochs key must be absent (moved into flow)"
print("PASS")
    """.trimIndent())

    assertEquals(0, exitCode, "Script failed:\n$output")
    assertContains(output, "PASS")
  }

  @Test
  fun `FederateConfig _to_json emits null optimizer for Flow Train(optimizer=None)`() {
    val taskDir = tmpDir.resolve("fc-json-fedsgd")
    val python = scaffoldAndGetPython(taskDir)

    val (exitCode, output) = runPython(python, """
import json
from ifed import FederateConfig, Flow
cfg = FederateConfig(flow=Flow.Train(optimizer=None))
result = cfg._to_json()
flow = result["flow"]
assert flow["kind"] == "train", f"Expected kind=train, got {flow['kind']}"
assert flow["optimizer"] is None, f"optimizer should be null for FedSGD, got {flow['optimizer']}"
print("PASS")
    """.trimIndent())

    assertEquals(0, exitCode, "Script failed:\n$output")
    assertContains(output, "PASS")
  }

  @Test
  fun `FederateConfig _to_json emits kind=evaluate for Flow Evaluate`() {
    val taskDir = tmpDir.resolve("fc-json-evaluate")
    val python = scaffoldAndGetPython(taskDir)

    val (exitCode, output) = runPython(python, """
import json
from ifed import FederateConfig, Flow
cfg = FederateConfig(flow=Flow.Evaluate())
result = cfg._to_json()
flow = result["flow"]
assert flow["kind"] == "evaluate", f"Expected kind=evaluate, got {flow['kind']}"
assert "optimizer" not in flow, f"evaluate flow should not have optimizer key: {flow}"
assert "evaluate" not in flow, f"evaluate flow should not have evaluate sub-block: {flow}"
print("PASS")
    """.trimIndent())

    assertEquals(0, exitCode, "Script failed:\n$output")
    assertContains(output, "PASS")
  }

  @Test
  fun `FederateConfig _to_json does not emit top-level optimizer key`() {
    val taskDir = tmpDir.resolve("fc-no-toplevel-opt")
    val python = scaffoldAndGetPython(taskDir)

    val (exitCode, output) = runPython(python, """
from ifed import FederateConfig, Flow, Optimizer
cfg = FederateConfig(flow=Flow.Train(optimizer=Optimizer.Adam(lr=0.001)))
result = cfg._to_json()
assert "optimizer" not in result, f"Top-level optimizer key must not exist; got keys: {list(result.keys())}"
assert "flow" in result, "flow key must exist"
print("PASS")
    """.trimIndent())

    assertEquals(0, exitCode, "Script failed:\n$output")
    assertContains(output, "PASS")
  }

  @Test
  fun `_reject_reserved_method_names rejects model class with a save method`() {
    val taskDir = tmpDir.resolve("rrmn-save")
    val planBundle = tmpDir.resolve("rrmn-save-bundle")
    planBundle.toFile().mkdirs()
    ifed("task pytorch $taskDir")

    taskDir.resolve("plan.py").toFile().writeText(
      """
import torch
import torch.nn as nn
from typing import Dict, NamedTuple
from ifed import Dataset, field, FederateConfig, Flow, Optimizer, load_params, dump_params

class AgentState(NamedTuple):
    params: Dict[str, torch.Tensor]
    metrics: Dict[str, float]

class Xs(Dataset):
    x = field(float)
    y = field(int)

class BadModel(nn.Module):
    def __init__(self):
        super().__init__()
        self.fc = nn.Linear(1, 2)

    def forward(self, data: Xs) -> torch.Tensor:
        return self.fc(data.x.unsqueeze(-1))

    def loss(self, output: torch.Tensor, data: Xs) -> torch.Tensor:
        return torch.nn.functional.cross_entropy(output, data.y.long())

    def load(self, state: AgentState) -> None:
        load_params(self, state.params)

    def dump(self) -> AgentState:
        return AgentState(params=dump_params(self), metrics={"_": 0.0})

    def save(self) -> None:
        pass

    @staticmethod
    def federate() -> FederateConfig:
        return FederateConfig(flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.01)))

def init(): pass
def prepare(s): pass
def aggregate(states): pass
def finalize(a, i): pass
def test(): pass
      """.trimIndent()
    )

    val plan = PytorchTaskPlan(taskDir, planBundle)
    try {
      plan.serialize()
      throw AssertionError("Expected compilation to fail for model with 'save' method")
    } catch (e: Exception) {
      val msg = e.message ?: ""
      assertTrue(
        msg.contains("save", ignoreCase = true),
        "Error should mention 'save'; got: $msg"
      )
      assertTrue(
        msg.contains("dump", ignoreCase = true) || msg.contains("reserved", ignoreCase = true),
        "Error should mention 'dump' or 'reserved'; got: $msg"
      )
    }
  }

  @Test
  fun `_reject_reserved_method_names accepts a model class with a dump method`() {
    val taskDir = tmpDir.resolve("rrmn-dump-ok")
    val planBundle = tmpDir.resolve("rrmn-dump-ok-bundle")
    planBundle.toFile().mkdirs()
    ifed("task pytorch $taskDir")

    taskDir.resolve("plan.py").toFile().writeText(
      """
import torch
import torch.nn as nn
from typing import Dict, NamedTuple
from ifed import Dataset, field, FederateConfig, Flow, Optimizer, load_params, dump_params

class AgentState(NamedTuple):
    params: Dict[str, torch.Tensor]
    metrics: Dict[str, float]

class Xs(Dataset):
    x = field(float)
    y = field(int)

class GoodModel(nn.Module):
    def __init__(self):
        super().__init__()
        self.fc = nn.Linear(1, 2)

    def forward(self, data: Xs) -> torch.Tensor:
        return self.fc(data.x.unsqueeze(-1))

    def loss(self, output: torch.Tensor, data: Xs) -> torch.Tensor:
        return torch.nn.functional.cross_entropy(output, data.y.long())

    def load(self, state: AgentState) -> None:
        load_params(self, state.params)

    def dump(self) -> AgentState:
        return AgentState(params=dump_params(self), metrics={"_": 0.0})

    @staticmethod
    def federate() -> FederateConfig:
        return FederateConfig(flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.01)))

def init(): pass
def prepare(s): pass
def aggregate(states): pass
def finalize(a, i): pass
def test(): pass
      """.trimIndent()
    )

    val plan = PytorchTaskPlan(taskDir, planBundle)
    plan.serialize()
  }

  @Test
  fun `_prepare_load_dump_methods rejects model class missing load method`() {
    val taskDir = tmpDir.resolve("pldm-no-load")
    val planBundle = tmpDir.resolve("pldm-no-load-bundle")
    planBundle.toFile().mkdirs()
    ifed("task pytorch $taskDir")

    taskDir.resolve("plan.py").toFile().writeText(
      """
import torch
import torch.nn as nn
from typing import Dict, NamedTuple
from ifed import Dataset, field, FederateConfig, Flow, Optimizer, load_params, dump_params

class AgentState(NamedTuple):
    params: Dict[str, torch.Tensor]
    metrics: Dict[str, float]

class Xs(Dataset):
    x = field(float)
    y = field(int)

class NoLoadModel(nn.Module):
    def __init__(self):
        super().__init__()
        self.fc = nn.Linear(1, 2)

    def forward(self, data: Xs) -> torch.Tensor:
        return self.fc(data.x.unsqueeze(-1))

    def loss(self, output: torch.Tensor, data: Xs) -> torch.Tensor:
        return torch.nn.functional.cross_entropy(output, data.y.long())

    # load() is intentionally absent

    def dump(self) -> AgentState:
        return AgentState(params=dump_params(self), metrics={"_": 0.0})

    @staticmethod
    def federate() -> FederateConfig:
        return FederateConfig(flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.01)))

def init(): pass
def prepare(s): pass
def aggregate(states): pass
def finalize(a, i): pass
def test(): pass
      """.trimIndent()
    )

    val plan = PytorchTaskPlan(taskDir, planBundle)
    try {
      plan.serialize()
      throw AssertionError("Expected compilation to fail when load() is missing")
    } catch (e: Exception) {
      val msg = e.message ?: ""
      assertTrue(
        msg.contains("load", ignoreCase = true),
        "Error should mention 'load'; got: $msg"
      )
    }
  }

  @Test
  fun `_prepare_load_dump_methods rejects model class missing dump method`() {
    val taskDir = tmpDir.resolve("pldm-no-dump")
    val planBundle = tmpDir.resolve("pldm-no-dump-bundle")
    planBundle.toFile().mkdirs()
    ifed("task pytorch $taskDir")

    taskDir.resolve("plan.py").toFile().writeText(
      """
import torch
import torch.nn as nn
from typing import Dict, NamedTuple
from ifed import Dataset, field, FederateConfig, Flow, Optimizer, load_params, dump_params

class AgentState(NamedTuple):
    params: Dict[str, torch.Tensor]
    metrics: Dict[str, float]

class Xs(Dataset):
    x = field(float)
    y = field(int)

class NoDumpModel(nn.Module):
    def __init__(self):
        super().__init__()
        self.fc = nn.Linear(1, 2)

    def forward(self, data: Xs) -> torch.Tensor:
        return self.fc(data.x.unsqueeze(-1))

    def loss(self, output: torch.Tensor, data: Xs) -> torch.Tensor:
        return torch.nn.functional.cross_entropy(output, data.y.long())

    def load(self, state: AgentState) -> None:
        load_params(self, state.params)

    # dump() is intentionally absent

    @staticmethod
    def federate() -> FederateConfig:
        return FederateConfig(flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.01)))

def init(): pass
def prepare(s): pass
def aggregate(states): pass
def finalize(a, i): pass
def test(): pass
      """.trimIndent()
    )

    val plan = PytorchTaskPlan(taskDir, planBundle)
    try {
      plan.serialize()
      throw AssertionError("Expected compilation to fail when dump() is missing")
    } catch (e: Exception) {
      val msg = e.message ?: ""
      assertTrue(
        msg.contains("dump", ignoreCase = true),
        "Error should mention 'dump'; got: $msg"
      )
    }
  }

  @Test
  fun `_prepare_load_dump_methods accepts well-formed model with both load and dump`() {
    val taskDir = tmpDir.resolve("pldm-both-ok")
    val planBundle = tmpDir.resolve("pldm-both-ok-bundle")
    planBundle.toFile().mkdirs()
    ifed("task pytorch $taskDir")

    taskDir.resolve("plan.py").toFile().writeText(
      """
import torch
import torch.nn as nn
from typing import Dict, NamedTuple
from ifed import Dataset, field, FederateConfig, Flow, Optimizer, load_params, dump_params

class AgentState(NamedTuple):
    params: Dict[str, torch.Tensor]
    metrics: Dict[str, float]

class Xs(Dataset):
    x = field(float)
    y = field(int)

class GoodModel(nn.Module):
    def __init__(self):
        super().__init__()
        self.fc = nn.Linear(1, 2)

    def forward(self, data: Xs) -> torch.Tensor:
        return self.fc(data.x.unsqueeze(-1))

    def loss(self, output: torch.Tensor, data: Xs) -> torch.Tensor:
        return torch.nn.functional.cross_entropy(output, data.y.long())

    def load(self, state: AgentState) -> None:
        load_params(self, state.params)

    def dump(self) -> AgentState:
        return AgentState(params=dump_params(self), metrics={"_": 0.0})

    @staticmethod
    def federate() -> FederateConfig:
        return FederateConfig(flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.01)))

def init(): pass
def prepare(s): pass
def aggregate(states): pass
def finalize(a, i): pass
def test(): pass
      """.trimIndent()
    )

    val plan = PytorchTaskPlan(taskDir, planBundle)
    plan.serialize()
  }

  @Test
  fun `_prepare_load_dump_methods marks load and dump with torchscript_modifier (export)`() {
    val taskDir = tmpDir.resolve("pldm-export-attr")
    val python = scaffoldAndGetPython(taskDir)

    val (exitCode, output) = runPythonWithCompilePlan(python, """
import torch
import torch.nn as nn
from typing import Dict, NamedTuple
from ifed import Dataset, load_params, dump_params

class AgentState(NamedTuple):
    params: Dict[str, torch.Tensor]
    metrics: Dict[str, float]

class MyModel(nn.Module):
    def __init__(self):
        super().__init__()
        self.fc = nn.Linear(1, 2)

    def load(self, state: AgentState) -> None:
        load_params(self, state.params)

    def dump(self) -> AgentState:
        return AgentState(params=dump_params(self), metrics={"_": 0.0})

import importlib.util, os
spec = importlib.util.spec_from_file_location("compile_plan", "compile_plan.py")
compile_plan_mod = importlib.util.module_from_spec(spec)
spec.loader.exec_module(compile_plan_mod)

compile_plan_mod._prepare_load_dump_methods(MyModel)

load_method = getattr(MyModel, 'load')
dump_method = getattr(MyModel, 'dump')

assert getattr(load_method, '_torchscript_modifier', None) is not None, \
    "load method must have _torchscript_modifier set (torch.jit.export)"
assert getattr(dump_method, '_torchscript_modifier', None) is not None, \
    "dump method must have _torchscript_modifier set (torch.jit.export)"
print("PASS")
    """.trimIndent())

    assertEquals(0, exitCode, "Script failed:\n$output")
    assertContains(output, "PASS")
  }

  @Test
  fun `_prepare_load_dump_methods does not mutate method bodies (no AST rewrite in Phase 1A)`() {
    val taskDir = tmpDir.resolve("pldm-no-mutation")
    val python = scaffoldAndGetPython(taskDir)

    val (exitCode, output) = runPythonWithCompilePlan(python, """
import torch
import torch.nn as nn
import inspect
from typing import Dict, NamedTuple
from ifed import Dataset, load_params, dump_params

class AgentState(NamedTuple):
    params: Dict[str, torch.Tensor]
    metrics: Dict[str, float]

class MyModel(nn.Module):
    def __init__(self):
        super().__init__()
        self.fc = nn.Linear(1, 2)

    def load(self, state: AgentState) -> None:
        load_params(self, state.params)

    def dump(self) -> AgentState:
        return AgentState(params=dump_params(self), metrics={"_": 0.0})

# Capture source BEFORE running _prepare_load_dump_methods
load_source_before = inspect.getsource(MyModel.load)
dump_source_before = inspect.getsource(MyModel.dump)

import importlib.util
spec = importlib.util.spec_from_file_location("compile_plan", "compile_plan.py")
compile_plan_mod = importlib.util.module_from_spec(spec)
spec.loader.exec_module(compile_plan_mod)

compile_plan_mod._prepare_load_dump_methods(MyModel)

# Sources must be byte-identical after preparation (no AST rewrite in Phase 1A)
load_source_after = inspect.getsource(MyModel.load)
dump_source_after = inspect.getsource(MyModel.dump)

assert load_source_before == load_source_after, \
    f"load() body was mutated — Phase 1A must not rewrite bodies.\\nBefore: {load_source_before}\\nAfter: {load_source_after}"
assert dump_source_before == dump_source_after, \
    f"dump() body was mutated — Phase 1A must not rewrite bodies.\\nBefore: {dump_source_before}\\nAfter: {dump_source_after}"
print("PASS")
    """.trimIndent())

    assertEquals(0, exitCode, "Script failed:\n$output")
    assertContains(output, "PASS")
  }

  @Test
  fun `_validate_federate_config rejects old FederateConfig(optimizer=) shape (raises in __init__)`() {
    val taskDir = tmpDir.resolve("vfc-old-shape")
    val planBundle = tmpDir.resolve("vfc-old-shape-bundle")
    planBundle.toFile().mkdirs()
    ifed("task pytorch $taskDir")

    taskDir.resolve("plan.py").toFile().writeText(
      """
import torch
import torch.nn as nn
from typing import Dict, NamedTuple
import ifed
from ifed import Dataset, field, FederateConfig, Optimizer

class AgentState(NamedTuple):
    params: Dict[str, torch.Tensor]
    metrics: Dict[str, float]

class Xs(Dataset):
    x = field(float)
    y = field(int)

class OldShapeModel(nn.Module):
    def __init__(self):
        super().__init__()
        self.fc = nn.Linear(1, 2)

    def forward(self, data: Xs) -> torch.Tensor:
        return self.fc(data.x.unsqueeze(-1))

    def loss(self, output: torch.Tensor, data: Xs) -> torch.Tensor:
        return torch.nn.functional.cross_entropy(output, data.y.long())

    def load(self, state: AgentState) -> None:
        load_params(self, state.params)

    def dump(self) -> AgentState:
        return AgentState(params=dump_params(self), metrics={"_": 0.0})

    @staticmethod
    def federate() -> FederateConfig:
        return FederateConfig(optimizer=Optimizer.Sgd(lr=0.01))

def init(): pass
def prepare(s): pass
def aggregate(states): pass
def finalize(a, i): pass
def test(): pass
      """.trimIndent()
    )

    val plan = PytorchTaskPlan(taskDir, planBundle)
    try {
      plan.serialize()
      throw AssertionError("Expected compilation to fail for old FederateConfig(optimizer=...) shape")
    } catch (e: Exception) {
      val msg = e.message ?: ""
      assertTrue(
        msg.isNotEmpty(),
        "Exception message should not be empty"
      )
    }
  }

  @Test
  fun `_validate_federate_config rejects dump() without return type annotation`() {
    val taskDir = tmpDir.resolve("vfc-no-return")
    val planBundle = tmpDir.resolve("vfc-no-return-bundle")
    planBundle.toFile().mkdirs()
    ifed("task pytorch $taskDir")

    taskDir.resolve("plan.py").toFile().writeText(
      """
import torch
import torch.nn as nn
from typing import Dict, NamedTuple
from ifed import Dataset, field, FederateConfig, Flow, Optimizer, load_params, dump_params

class AgentState(NamedTuple):
    params: Dict[str, torch.Tensor]
    metrics: Dict[str, float]

class Xs(Dataset):
    x = field(float)
    y = field(int)

class MissingReturnAnnotation(nn.Module):
    def __init__(self):
        super().__init__()
        self.fc = nn.Linear(1, 2)

    def forward(self, data: Xs) -> torch.Tensor:
        return self.fc(data.x.unsqueeze(-1))

    def loss(self, output: torch.Tensor, data: Xs) -> torch.Tensor:
        return torch.nn.functional.cross_entropy(output, data.y.long())

    def load(self, state: AgentState) -> None:
        load_params(self, state.params)

    def dump(self):  # no return annotation!
        return AgentState(params=dump_params(self), metrics={"_": 0.0})

    @staticmethod
    def federate() -> FederateConfig:
        return FederateConfig(flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.01)))

def init(): pass
def prepare(s): pass
def aggregate(states): pass
def finalize(a, i): pass
def test(): pass
      """.trimIndent()
    )

    val plan = PytorchTaskPlan(taskDir, planBundle)
    try {
      plan.serialize()
      throw AssertionError("Expected compilation to fail when dump() has no return annotation")
    } catch (e: Exception) {
      val msg = e.message ?: ""
      assertTrue(
        msg.contains("dump", ignoreCase = true) || msg.contains("annotation", ignoreCase = true),
        "Error should mention 'dump' or 'annotation'; got: $msg"
      )
    }
  }

  @Test
  fun `_validate_federate_config rejects dump() returning a non-NamedTuple class`() {
    val taskDir = tmpDir.resolve("vfc-bad-state-class")
    val planBundle = tmpDir.resolve("vfc-bad-state-class-bundle")
    planBundle.toFile().mkdirs()
    ifed("task pytorch $taskDir")

    taskDir.resolve("plan.py").toFile().writeText(
      """
import torch
import torch.nn as nn
from dataclasses import dataclass
from typing import Dict
from ifed import Dataset, field, FederateConfig, Flow, Optimizer, load_params, dump_params

@dataclass
class NotANamedTuple:
    params: Dict[str, torch.Tensor]

class Xs(Dataset):
    x = field(float)
    y = field(int)

class BadDumpAnnotation(nn.Module):
    def __init__(self):
        super().__init__()
        self.fc = nn.Linear(1, 2)

    def forward(self, data: Xs) -> torch.Tensor:
        return self.fc(data.x.unsqueeze(-1))

    def loss(self, output: torch.Tensor, data: Xs) -> torch.Tensor:
        return torch.nn.functional.cross_entropy(output, data.y.long())

    def load(self, state: NotANamedTuple) -> None:
        load_params(self, state.params)

    def dump(self) -> NotANamedTuple:  # dataclass, not NamedTuple
        return NotANamedTuple(params=dump_params(self))

    @staticmethod
    def federate() -> FederateConfig:
        return FederateConfig(flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.01)))

def init(): pass
def prepare(s): pass
def aggregate(states): pass
def finalize(a, i): pass
def test(): pass
      """.trimIndent()
    )

    val plan = PytorchTaskPlan(taskDir, planBundle)
    try {
      plan.serialize()
      throw AssertionError("Expected compilation to fail when dump() returns a dataclass (not NamedTuple)")
    } catch (e: Exception) {
      val msg = e.message ?: ""
      assertTrue(
        msg.isNotEmpty(),
        "Exception message should not be empty"
      )
    }
  }

  @Test
  fun `_validate_federate_config rejects FedSGD plan with local_epochs=2`() {
    val taskDir = tmpDir.resolve("vfc-fedsgd-multi")
    val planBundle = tmpDir.resolve("vfc-fedsgd-multi-bundle")
    planBundle.toFile().mkdirs()
    ifed("task pytorch $taskDir")

    taskDir.resolve("plan.py").toFile().writeText(
      """
import torch
import torch.nn as nn
from typing import Dict, NamedTuple
from ifed import Dataset, field, FederateConfig, Flow, load_params, dump_params

class AgentState(NamedTuple):
    params: Dict[str, torch.Tensor]
    metrics: Dict[str, float]

class Xs(Dataset):
    x = field(float)
    y = field(int)

class FedSGDMultiEpoch(nn.Module):
    def __init__(self):
        super().__init__()
        self.fc = nn.Linear(1, 2)

    def forward(self, data: Xs) -> torch.Tensor:
        return self.fc(data.x.unsqueeze(-1))

    def loss(self, output: torch.Tensor, data: Xs) -> torch.Tensor:
        return torch.nn.functional.cross_entropy(output, data.y.long())

    def load(self, state: AgentState) -> None:
        load_params(self, state.params)

    def dump(self) -> AgentState:
        return AgentState(params=dump_params(self), metrics={"_": 0.0})

    @staticmethod
    def federate() -> FederateConfig:
        return FederateConfig(
            flow=Flow.Train(optimizer=None, local_epochs=2),  # FedSGD with multi-epoch — rejected
        )

def init(): pass
def prepare(s): pass
def aggregate(states): pass
def finalize(a, i): pass
def test(): pass
      """.trimIndent()
    )

    val plan = PytorchTaskPlan(taskDir, planBundle)
    try {
      plan.serialize()
      throw AssertionError("Expected compilation to fail for FedSGD + local_epochs=2")
    } catch (e: Exception) {
      val msg = e.message ?: ""
      assertTrue(
        msg.contains("local_epochs", ignoreCase = true) || msg.contains("FedSGD", ignoreCase = true),
        "Error should mention 'local_epochs' or 'FedSGD'; got: $msg"
      )
    }
  }

  @Test
  fun `complete well-formed Phase 1A plan compiles and config flow block has correct kind`() {
    // Verifies via direct compile_plan.py call; Kotlin re-serializer would drop `flow`.
    val taskDir = tmpDir.resolve("phase1a-full-plan")
    val python = scaffoldAndGetPython(taskDir)

    val planSource = """
import torch
import torch.nn as nn
from typing import Dict, NamedTuple
from ifed import Dataset, field, FederateConfig, Flow, Optimizer, load_params, dump_params

class AgentState(NamedTuple):
    params: Dict[str, torch.Tensor]
    metrics: Dict[str, float]

class AggrState(NamedTuple):
    params: Dict[str, torch.Tensor]
    metrics: Dict[str, float]

class ServerState(NamedTuple):
    model_params: Dict[str, torch.Tensor]
    round: int

class InterState(NamedTuple):
    round: int

class Xs(Dataset):
    x = field(float)
    y = field(int)

class LinearModel(nn.Module):
    def __init__(self):
        super().__init__()
        self.fc = nn.Linear(1, 2)

    def forward(self, data: Xs) -> torch.Tensor:
        return self.fc(data.x.unsqueeze(-1))

    def loss(self, output: torch.Tensor, data: Xs) -> torch.Tensor:
        return torch.nn.functional.cross_entropy(output, data.y.long())

    def load(self, state: AgentState) -> None:
        load_params(self, state.params)

    def dump(self) -> AgentState:
        return AgentState(params=dump_params(self), metrics={"_": 0.0})

    @staticmethod
    def federate() -> FederateConfig:
        return FederateConfig(
            flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.01)),
            batch_size=16,
        )

def init() -> ServerState:
    return ServerState(model_params=LinearModel().state_dict(), round=0)

def prepare(server_state: ServerState):
    return AgentState(params=server_state.model_params, metrics={}), InterState(round=server_state.round)

def aggregate(agent_states):
    return AggrState(
        params={k: torch.stack([s.params[k] for s in agent_states]).mean(0) for k in agent_states[0].params},
        metrics={},
    )

def finalize(aggr_state: AggrState, inter_state: InterState) -> ServerState:
    return ServerState(model_params=aggr_state.params, round=inter_state.round + 1)

def test(): pass
    """.trimIndent()

    taskDir.resolve("plan.py").toFile().writeText(planSource)

    // Invoke compile_plan.py directly via Python, mirroring the helper pattern
    // already used by other tests in this file. The resulting federate_config.json
    // is the Python-emitted authoritative source for the new `flow` shape.
    val (exitCode, output) = runPythonWithCompilePlan(python, """
import os, json, sys, importlib.util

# Import compile_plan from the working directory (extracted by runPythonWithCompilePlan).
spec = importlib.util.spec_from_file_location("compile_plan", "compile_plan.py")
compile_plan_mod = importlib.util.module_from_spec(spec)
spec.loader.exec_module(compile_plan_mod)

plan_path = "${pyEscape(taskDir.resolve("plan.py").toAbsolutePath())}"
model_pt = "model.pt"
model_class_txt = "model_class.txt"
config_json_path = "federate_config.json"

# compile_plan.compile_plan reads --extract-config from sys.argv.
sys.argv = ["compile_plan.py", plan_path, model_pt, model_class_txt,
            "--extract-config", config_json_path]
compile_plan_mod.compile_plan(plan_path, model_pt, model_class_txt)

with open(config_json_path) as f:
    cfg = json.load(f)

assert "flow" in cfg, f"Top-level config must contain 'flow'; got keys: {list(cfg.keys())}"
assert "optimizer" not in cfg, f"Top-level 'optimizer' must be absent; got keys: {list(cfg.keys())}"
assert "local_epochs" not in cfg, f"Top-level 'local_epochs' must be absent (moved into flow); got keys: {list(cfg.keys())}"

flow = cfg["flow"]
assert flow.get("kind") == "train", f"flow.kind must be 'train'; got {flow.get('kind')}"
assert "optimizer" in flow, f"flow must contain 'optimizer'; got keys: {list(flow.keys())}"
assert flow["optimizer"] is not None, "flow.optimizer must be non-null for Sgd"
assert "local_epochs" in flow, f"flow must contain 'local_epochs' (moved from top level); got keys: {list(flow.keys())}"
assert flow["local_epochs"] == 1, f"flow.local_epochs default must be 1; got {flow['local_epochs']}"

print("PASS")
    """.trimIndent())

    assertEquals(0, exitCode, "compile_plan invocation failed:\n$output")
    assertContains(output, "PASS")
  }
}
