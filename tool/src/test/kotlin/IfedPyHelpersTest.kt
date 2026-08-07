package org.jetbrains.ifed.tool

import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Pure-Python unit tests for ifed.py helpers via the test venv. */
@Timeout(value = 1, unit = TimeUnit.MINUTES)
@Tag("pytorch")
class IfedPyHelpersTest {

  @TempDir
  lateinit var tmpDir: Path

  private val python: String by lazy {
    val venvDir = requireNotNull(System.getProperty("pytorch.test.venv")) {
      "pytorch.test.venv system property not set; run via Gradle `:tool:test`"
    }
    Path.of(venvDir, "bin", "python").toString()
  }

  @Suppress("UNUSED_PARAMETER")
  private fun installPythonModules(dir: Path) {
    // packages are installed in the venv — no file staging needed
  }

  private fun runPython(dir: Path, script: String): Pair<Int, String> {
    val scriptFile = dir.resolve("_test_script.py")
    Files.writeString(scriptFile, script)
    val process = ProcessBuilder(python, scriptFile.toString())
      .redirectErrorStream(true)
      .directory(dir.toFile())
      .start()
    val output = process.inputStream.bufferedReader().readText()
    return process.waitFor() to output
  }

  private fun assertExits0(dir: Path, script: String) {
    val (code, output) = runPython(dir, script)
    assertEquals(0, code, "Python script failed:\n$output")
  }

  private fun assertExitsNonZero(dir: Path, script: String, messageContains: String? = null): String {
    val (code, output) = runPython(dir, script)
    assertTrue(code != 0, "Expected script to fail but it exited 0.\nOutput:\n$output")
    if (messageContains != null) {
      assertContains(output, messageContains, ignoreCase = true,
        message = "Expected '$messageContains' in output:\n$output")
    }
    return output
  }


  @Test
  fun `helper rewriter recognizes qualified ifed load_params and dump_params calls`() {
    installPythonModules(tmpDir)
    val planFile = tmpDir.resolve("plan_qualified.py")
    Files.writeString(planFile, """
import torch
import torch.nn as nn
from typing import Dict, NamedTuple
import ifed
from ifed import Dataset, Float, FederatedModel, Flow, Optimizer

class AgentState(NamedTuple):
    params: Dict[str, torch.Tensor]
    metrics: Dict[str, float]

class Xs(Dataset):
    x = Float()

class M(FederatedModel):
    def __init__(self):
        super().__init__(
            flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.01)),
            batch_size=1,
        )
        self.fc = nn.Linear(1, 1)

    def source(self, data: Xs) -> Dict[str, torch.Tensor]:
        return data.tensors()

    def forward(self, data: Dict[str, torch.Tensor]) -> torch.Tensor:
        return self.fc(data['x'].unsqueeze(-1))

    def loss(self, output: torch.Tensor, data: Dict[str, torch.Tensor]) -> torch.Tensor:
        return output.sum()

    def load(self, state: AgentState) -> None:
        ifed.load_params(state.params)

    def dump(self) -> AgentState:
        return AgentState(params=ifed.dump_params(), metrics={})
""".trimIndent())
    assertExits0(tmpDir, """
import sys
sys.path.insert(0, ".")
import importlib.util
import libcst

import ifed_compiler.plan as cp_plan; import ifed_compiler.rewriter as cp_rewriter

loaded, plan_dir = cp_plan._load_plan("${planFile.toAbsolutePath()}")
model_class = cp_plan.detect(loaded)

ifed_aliases, bare_imported = cp_plan._detect_ifed_import_context(model_class)
assert "ifed" in ifed_aliases, f"Expected 'ifed' in aliases, got {ifed_aliases!r}"
assert not bare_imported, f"Expected no bare imports, got {bare_imported!r}"

import torch

import inspect, textwrap
class_source = textwrap.dedent(inspect.getsource(model_class))
tree = libcst.parse_module(class_source)
rewriter = cp_rewriter.PlanRewriter(
    erased_params={},
    erased_returns={},
    constants={},
    const_types={},
    qualifiers={"ifed"},
    macros={
        "load_params": cp_rewriter._OpCall("load_params"),
        "dump_params": cp_rewriter._OpCall("dump_params"),
    },
    macro_bare=set(),
)
tree = tree.visit(rewriter)
src = tree.code

assert "torch.ops.ifed.load_params(" in src, f"qualified ifed.load_params not pointed at the op:\n{src}"
assert "torch.ops.ifed.dump_params(" in src, f"qualified ifed.dump_params not pointed at the op:\n{src}"
print("PASS")
""".trimIndent())
  }

  @Test
  fun `helper rewriter recognizes bare-imported load_params and dump_params calls`() {
    installPythonModules(tmpDir)
    val planFile = tmpDir.resolve("plan_bare.py")
    Files.writeString(planFile, """
import torch
import torch.nn as nn
from typing import Dict, NamedTuple
from ifed import Dataset, Float, FederatedModel, Flow, Optimizer, load_params, dump_params

class AgentState(NamedTuple):
    params: Dict[str, torch.Tensor]
    metrics: Dict[str, float]

class Xs(Dataset):
    x = Float()

class M(FederatedModel):
    def __init__(self):
        super().__init__(
            flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.01)),
            batch_size=1,
        )
        self.fc = nn.Linear(1, 1)

    def source(self, data: Xs) -> Dict[str, torch.Tensor]:
        return data.tensors()

    def forward(self, data: Dict[str, torch.Tensor]) -> torch.Tensor:
        return self.fc(data['x'].unsqueeze(-1))

    def loss(self, output: torch.Tensor, data: Dict[str, torch.Tensor]) -> torch.Tensor:
        return output.sum()

    def load(self, state: AgentState) -> None:
        load_params(state.params)

    def dump(self) -> AgentState:
        return AgentState(params=dump_params(), metrics={"_": 0.0})
""".trimIndent())
    assertExits0(tmpDir, """
import sys
sys.path.insert(0, ".")
import importlib.util
import libcst

import ifed_compiler.plan as cp_plan; import ifed_compiler.rewriter as cp_rewriter

loaded, plan_dir = cp_plan._load_plan("${planFile.toAbsolutePath()}")
model_class = cp_plan.detect(loaded)

ifed_aliases, bare_imported = cp_plan._detect_ifed_import_context(model_class)
assert "load_params" in bare_imported, f"Expected 'load_params' in bare_imported, got {bare_imported!r}"
assert "dump_params" in bare_imported, f"Expected 'dump_params' in bare_imported, got {bare_imported!r}"


import inspect, textwrap
class_source = textwrap.dedent(inspect.getsource(model_class))
tree = libcst.parse_module(class_source)
rewriter = cp_rewriter.PlanRewriter(
    erased_params={},
    erased_returns={},
    constants={},
    const_types={},
    qualifiers=set(),
    macros={
        "load_params": cp_rewriter._OpCall("load_params"),
        "dump_params": cp_rewriter._OpCall("dump_params"),
    },
    macro_bare={"load_params", "dump_params"},
)
tree = tree.visit(rewriter)
src = tree.code

assert "torch.ops.ifed.load_params(" in src, f"load_params not pointed at the op:\n{src}"
assert "torch.ops.ifed.dump_params(" in src, f"dump_params not pointed at the op:\n{src}"
print("PASS")
""".trimIndent())
  }

  @Test
  fun `detect raises when multiple models have federate`() {
    installPythonModules(tmpDir)
    val planFile = tmpDir.resolve("plan_multi.py")
    Files.writeString(planFile, """
import torch
import torch.nn as nn
from ifed import FederatedModel, Flow, Optimizer

class ModelA(FederatedModel):
    def __init__(self):
        super().__init__(
            flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.01)),
            batch_size=1,
        )
        self.fc = nn.Linear(1, 1)
    def forward(self, x: torch.Tensor) -> torch.Tensor:
        return self.fc(x)

class ModelB(FederatedModel):
    def __init__(self):
        super().__init__(
            flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.01)),
            batch_size=1,
        )
        self.fc = nn.Linear(1, 1)
    def forward(self, x: torch.Tensor) -> torch.Tensor:
        return self.fc(x)
""".trimIndent())
    assertExitsNonZero(tmpDir, """
import sys
sys.path.insert(0, ".")
import importlib.util

import ifed_compiler.plan as cp_plan; import ifed_compiler.rewriter as cp_rewriter

loaded, plan_dir = cp_plan._load_plan("${planFile.toAbsolutePath()}")
cp_plan.detect(loaded)
""".trimIndent(), "multiple")
  }

  @Test
  fun `is_foldable_enum detects IntEnum and IntFlag`() {
    installPythonModules(tmpDir)
    assertExits0(tmpDir, """
import sys
sys.path.insert(0, ".")
import importlib.util

import ifed_compiler.plan as cp_plan; import ifed_compiler.rewriter as cp_rewriter

from enum import IntEnum, IntFlag

class Color(IntEnum):
    RED = 1
    GREEN = 2
    BLUE = 3

class Flags(IntFlag):
    A = 1
    B = 2

# IntEnum
result = cp_plan._is_foldable_enum(Color)
assert result == {"RED": 1, "GREEN": 2, "BLUE": 3}, f"got {result}"

# IntFlag (separate from IntEnum in Python 3.11+)
result = cp_plan._is_foldable_enum(Flags)
assert result is not None, f"IntFlag not detected"
assert result["A"] == 1 and result["B"] == 2

# Non-enum returns None
assert cp_plan._is_foldable_enum(int) is None
assert cp_plan._is_foldable_enum(str) is None

print("PASS")
""".trimIndent())
  }

  @Test
  fun `PlanRewriter folds custom IntEnum constants`() {
    installPythonModules(tmpDir)
    assertExits0(tmpDir, """
import sys
sys.path.insert(0, ".")
import importlib.util
import libcst

import ifed_compiler.plan as cp_plan; import ifed_compiler.rewriter as cp_rewriter

source = '''
class M(nn.Module):
    def forward(self, mode: AggMode) -> torch.Tensor:
        if mode == AggMode.MEAN:
            return torch.tensor(0)
        return torch.tensor(1)
'''

tree = libcst.parse_module(source)
rewriter = cp_rewriter.PlanRewriter(
    erased_params={},
    erased_returns={},
    constants={"AggMode": {"MEAN": 0, "MEDIAN": 1}},
    const_types={"AggMode": "int"},
    qualifiers=set(),
    macros={},
    macro_bare=set(),
)
tree = tree.visit(rewriter)
src = tree.code

assert "mode: int" in src, f"annotation not rewritten:\n{src}"
assert "AggMode.MEAN" not in src, f"enum reference not folded:\n{src}"
assert "mode == 0" in src, f"expected literal 0:\n{src}"

print("PASS")
""".trimIndent())
  }

  @Test
  fun `discover_enums finds IntEnum from plan module namespace`() {
    installPythonModules(tmpDir)
    val planFile = tmpDir.resolve("plan_enum.py")
    Files.writeString(planFile, """
import torch
import torch.nn as nn
from typing import Dict, NamedTuple
from enum import IntEnum
from ifed import Dataset, Float, FederatedModel, Flow, Optimizer, EvalStage, load_params, dump_params

class MyMode(IntEnum):
    FAST = 10
    SLOW = 20

class AgentState(NamedTuple):
    params: Dict[str, torch.Tensor]
    metrics: Dict[str, float]

class Xs(Dataset):
    x = Float()

class M(FederatedModel):
    def __init__(self):
        super().__init__(
            flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.01)),
            batch_size=1,
        )
        self.fc = nn.Linear(1, 1)

    def source(self, data: Xs) -> Dict[str, torch.Tensor]:
        return data.tensors()

    def forward(self, data: Dict[str, torch.Tensor]) -> torch.Tensor:
        return self.fc(data['x'].unsqueeze(-1))

    def loss(self, output: torch.Tensor, data: Dict[str, torch.Tensor]) -> torch.Tensor:
        return output.sum()

    def load(self, state: AgentState) -> None:
        load_params(state.params)

    def dump(self) -> AgentState:
        return AgentState(params=dump_params(), metrics={"_": 0.0})
""".trimIndent())
    assertExits0(tmpDir, """
import sys
sys.path.insert(0, ".")
import importlib.util

import ifed_compiler.plan as cp_plan; import ifed_compiler.rewriter as cp_rewriter

loaded, plan_dir = cp_plan._load_plan("${planFile.toAbsolutePath()}")

constants, const_types = cp_plan._discover_enums(plan_dir)

# Must find user-defined MyMode
assert "MyMode" in constants, f"MyMode not found in {list(constants.keys())}"
assert constants["MyMode"] == {"FAST": 10, "SLOW": 20}, f"got {constants['MyMode']}"
assert const_types["MyMode"] == "int"

# Must also find EvalStage (imported from ifed)
assert "EvalStage" in constants, f"EvalStage not found in {list(constants.keys())}"
assert constants["EvalStage"]["BEFORE_TRAIN"] == 1

print("PASS")
""".trimIndent())
  }

}
