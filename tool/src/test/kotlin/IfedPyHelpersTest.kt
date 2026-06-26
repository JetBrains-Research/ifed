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
  fun `coalesce_prefixes returns empty tuple when frozen_names is empty`() {
    installPythonModules(tmpDir)
    assertExits0(tmpDir, """
import sys
sys.path.insert(0, ".")
from ifed_compiler.frozen import _coalesce_prefixes

prefixes, exacts = _coalesce_prefixes([], ["policy.weight", "policy.bias"])
assert prefixes == [], f"Expected [], got {prefixes!r}"
assert exacts == [], f"Expected [], got {exacts!r}"
""".trimIndent())
  }

  @Test
  fun `coalesce_prefixes returns flat leaf in exacts list when param has no dot`() {
    installPythonModules(tmpDir)
    assertExits0(tmpDir, """
import sys
sys.path.insert(0, ".")
from ifed_compiler.frozen import _coalesce_prefixes

prefixes, exacts = _coalesce_prefixes(["bias"], ["weight", "bias"])
assert prefixes == [], f"Expected [], got {prefixes!r}"
assert exacts == ["bias"], f"Expected ['bias'], got {exacts!r}"
""".trimIndent())
  }

  @Test
  fun `coalesce_prefixes emits top dot prefix when all params under that top are frozen`() {
    installPythonModules(tmpDir)
    assertExits0(tmpDir, """
import sys
sys.path.insert(0, ".")
from ifed_compiler.frozen import _coalesce_prefixes

frozen = ["ref_model.weight", "ref_model.bias"]
all_n  = ["policy.weight", "policy.bias", "ref_model.weight", "ref_model.bias"]
prefixes, exacts = _coalesce_prefixes(frozen, all_n)
assert prefixes == ["ref_model."], f"Expected ['ref_model.'], got {prefixes!r}"
assert exacts == [], f"Expected [], got {exacts!r}"
""".trimIndent())
  }

  @Test
  fun `coalesce_prefixes emits individual leaves in exacts when only some params under a top are frozen`() {
    installPythonModules(tmpDir)
    assertExits0(tmpDir, """
import sys
sys.path.insert(0, ".")
from ifed_compiler.frozen import _coalesce_prefixes

frozen = ["ref_model.weight"]
all_n  = ["policy.weight", "policy.bias", "ref_model.weight", "ref_model.bias"]
prefixes, exacts = _coalesce_prefixes(frozen, all_n)
assert prefixes == [], f"Expected [], got {prefixes!r}"
assert exacts == ["ref_model.weight"], f"Expected ['ref_model.weight'], got {exacts!r}"
""".trimIndent())
  }

  @Test
  fun `coalesce_prefixes coalesces multiple independent fully-frozen top-level submodules`() {
    installPythonModules(tmpDir)
    assertExits0(tmpDir, """
import sys
sys.path.insert(0, ".")
from ifed_compiler.frozen import _coalesce_prefixes

frozen = ["old_policy.weight", "old_policy.bias", "ref_model.weight", "ref_model.bias"]
all_n  = ["policy.weight", "policy.bias",
          "old_policy.weight", "old_policy.bias",
          "ref_model.weight", "ref_model.bias"]
prefixes, exacts = _coalesce_prefixes(frozen, all_n)
assert prefixes == ["old_policy.", "ref_model."], f"Expected ['old_policy.', 'ref_model.'], got {prefixes!r}"
assert exacts == [], f"Expected [], got {exacts!r}"
""".trimIndent())
  }

  @Test
  fun `coalesce_prefixes mixes coalesced prefix with remaining flat leaf`() {
    installPythonModules(tmpDir)
    assertExits0(tmpDir, """
import sys
sys.path.insert(0, ".")
from ifed_compiler.frozen import _coalesce_prefixes

frozen = ["ref_model.weight", "ref_model.bias", "bias"]
all_n  = ["weight", "bias", "ref_model.weight", "ref_model.bias"]
prefixes, exacts = _coalesce_prefixes(frozen, all_n)
assert prefixes == ["ref_model."], f"Expected ['ref_model.'], got {prefixes!r}"
assert exacts == ["bias"], f"Expected ['bias'], got {exacts!r}"
""".trimIndent())
  }

  @Test
  fun `coalesce_prefixes deduplicates repeated frozen names`() {
    installPythonModules(tmpDir)
    assertExits0(tmpDir, """
import sys
sys.path.insert(0, ".")
from ifed_compiler.frozen import _coalesce_prefixes

frozen = ["ref_model.weight", "ref_model.weight", "ref_model.bias"]
all_n  = ["policy.weight", "ref_model.weight", "ref_model.bias"]
prefixes, exacts = _coalesce_prefixes(frozen, all_n)
assert prefixes.count("ref_model.") == 1, f"Duplicate prefix in result: {prefixes!r}"
assert exacts == [], f"Expected [], got {exacts!r}"
""".trimIndent())
  }


  @Test
  fun `coalesce_prefixes prevents prefix collision between frozen short leaf and trainable long leaf`() {
    // Frozen root-level "w" must NOT prefix-match trainable "weight".
    installPythonModules(tmpDir)
    assertExits0(tmpDir, """
import sys
sys.path.insert(0, ".")
from ifed_compiler.frozen import _coalesce_prefixes
prefixes, exacts = _coalesce_prefixes(["w"], ["w", "weight"])
assert prefixes == [], f"Expected no prefixes, got {prefixes!r}"
assert exacts == ["w"], f"Expected ['w'] exact, got {exacts!r}"
""".trimIndent())
  }

  @Test
  fun `ifed load_params restores named params into a fresh model`() {
    installPythonModules(tmpDir)
    assertExits0(tmpDir, """
import sys
sys.path.insert(0, ".")
import torch
import torch.nn as nn
from ifed import load_params

torch.manual_seed(42)

class SimpleNet(nn.Module):
    def __init__(self):
        super().__init__()
        self.fc = nn.Linear(2, 3)

model = SimpleNet()
original_weight = model.fc.weight.detach().clone()

# Construct non-trivial params to load
new_params = {"fc.weight": original_weight * 2.0, "fc.bias": model.fc.bias.detach().clone() + 1.0}
load_params(model, new_params)

# Verify the weight was updated
loaded_weight = model.fc.weight.detach()
assert torch.allclose(loaded_weight, original_weight * 2.0), f"Expected updated weight, got {loaded_weight}"
print("PASS")
""".trimIndent())
  }

  @Test
  fun `ifed load_params tolerates extra keys in params (strict=False)`() {
    installPythonModules(tmpDir)
    assertExits0(tmpDir, """
import sys
sys.path.insert(0, ".")
import torch
import torch.nn as nn
from ifed import load_params

class SmallNet(nn.Module):
    def __init__(self):
        super().__init__()
        self.fc = nn.Linear(2, 2)

model = SmallNet()
original_weight = model.fc.weight.detach().clone()

# Include an extra key that doesn't exist in the model
params_with_extra = {
    "fc.weight": original_weight + 1.0,
    "nonexistent_layer.weight": torch.randn(4, 4),  # extra key
}
# Should NOT raise an exception
load_params(model, params_with_extra)

# The known key should have been updated
assert torch.allclose(model.fc.weight.detach(), original_weight + 1.0), "Known param not updated"
print("PASS")
""".trimIndent())
  }

  @Test
  fun `ifed load_params tolerates missing keys - missing param unchanged`() {
    installPythonModules(tmpDir)
    assertExits0(tmpDir, """
import sys
sys.path.insert(0, ".")
import torch
import torch.nn as nn
from ifed import load_params

class TwoLayerNet(nn.Module):
    def __init__(self):
        super().__init__()
        self.fc1 = nn.Linear(2, 4)
        self.fc2 = nn.Linear(4, 2)

model = TwoLayerNet()
original_fc2_weight = model.fc2.weight.detach().clone()

# Only supply fc1 params — fc2 should remain unchanged
params_partial = {"fc1.weight": model.fc1.weight.detach().clone() * 3.0}
load_params(model, params_partial)

# fc2 weight must be unchanged (missing key tolerance)
assert torch.allclose(model.fc2.weight.detach(), original_fc2_weight), \
    f"fc2 weight changed despite missing key: {model.fc2.weight}"
print("PASS")
""".trimIndent())
  }

  @Test
  fun `ifed load_params no-op on a model with no parameters`() {
    installPythonModules(tmpDir)
    assertExits0(tmpDir, """
import sys
sys.path.insert(0, ".")
import torch
import torch.nn as nn
from ifed import load_params

class EmptyModule(nn.Module):
    def forward(self, x):
        return x

model = EmptyModule()
# Should not raise even with an empty dict
load_params(model, {})
print("PASS")
""".trimIndent())
  }

  @Test
  fun `ifed dump_params returns weights when Flow Train(optimizer=Sgd)`() {
    installPythonModules(tmpDir)
    assertExits0(tmpDir, """
import sys
sys.path.insert(0, ".")
import torch
import torch.nn as nn
from ifed import FederatedModel, Flow, Optimizer, dump_params

torch.manual_seed(42)

class M(FederatedModel):
    def __init__(self):
        super().__init__(
            flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.01)),
            batch_size=1,
        )
        self.fc = nn.Linear(3, 2)

model = M()
original_weight = model.fc.weight.detach().clone()
original_bias = model.fc.bias.detach().clone()

# Even with populated grads, Flow.Train+optimizer must dump weights.
x = torch.randn(4, 3)
out = model.fc(x)
out.sum().backward()
assert model.fc.weight.grad is not None, "grad should be populated for the test setup"

result = dump_params(model)

assert set(result.keys()) == {"fc.weight", "fc.bias"}, f"Unexpected keys: {result.keys()}"
assert torch.allclose(result["fc.weight"], original_weight), \
    "Flow.Train(optimizer=Sgd) must return weights, not gradients (even when grads are populated)"
assert torch.allclose(result["fc.bias"], original_bias), "bias mismatch"
print("PASS")
""".trimIndent())
  }

  @Test
  fun `ifed dump_params returns gradients when Flow Train(optimizer=None) (FedSGD)`() {
    installPythonModules(tmpDir)
    assertExits0(tmpDir, """
import sys
sys.path.insert(0, ".")
import torch
import torch.nn as nn
from ifed import FederatedModel, Flow, dump_params

torch.manual_seed(42)

class M(FederatedModel):
    def __init__(self):
        super().__init__(
            flow=Flow.Train(optimizer=None),
            batch_size=1,
        )
        self.fc = nn.Linear(3, 2, bias=False)

model = M()
x = torch.randn(4, 3)
out = model.fc(x)
out.sum().backward()  # populate grads — required by FedSGD path

result = dump_params(model)

assert set(result.keys()) == {"fc.weight"}, f"Unexpected keys: {result.keys()}"
assert model.fc.weight.grad is not None, "grad should not be None"
assert torch.allclose(result["fc.weight"], model.fc.weight.grad.detach()), \
    "FedSGD dump must return gradients"
print("PASS")
""".trimIndent())
  }

  @Test
  fun `ifed dump_params returns weights when Flow Evaluate`() {
    installPythonModules(tmpDir)
    assertExits0(tmpDir, """
import sys
sys.path.insert(0, ".")
import torch
import torch.nn as nn
from ifed import FederatedModel, Flow, dump_params

torch.manual_seed(42)

class M(FederatedModel):
    def __init__(self):
        super().__init__(
            flow=Flow.Evaluate(),
            batch_size=1,
        )
        self.fc = nn.Linear(3, 2)

model = M()
original_weight = model.fc.weight.detach().clone()
original_bias = model.fc.bias.detach().clone()

result = dump_params(model)

assert set(result.keys()) == {"fc.weight", "fc.bias"}, f"Unexpected keys: {result.keys()}"
assert torch.allclose(result["fc.weight"], original_weight), "Flow.Evaluate must return weights"
assert torch.allclose(result["fc.bias"], original_bias), "bias mismatch"
print("PASS")
""".trimIndent())
  }

  @Test
  fun `ifed dump_params in FedSGD mode skips params whose grad is None`() {
    installPythonModules(tmpDir)
    assertExits0(tmpDir, """
import sys
sys.path.insert(0, ".")
import torch
import torch.nn as nn
from ifed import FederatedModel, Flow, dump_params

torch.manual_seed(42)

class M(FederatedModel):
    def __init__(self):
        super().__init__(
            flow=Flow.Train(optimizer=None),
            batch_size=1,
        )
        self.layer0 = nn.Linear(3, 4)
        self.layer1 = nn.Linear(4, 2)

model = M()
x = torch.randn(4, 3)
out = model.layer1(model.layer0(x))
out.sum().backward()

# Partial-grad state: layer1 cleared, layer0 populated.
model.layer1.weight.grad = None
model.layer1.bias.grad = None

result = dump_params(model)

assert "layer0.weight" in result, "layer0.weight should be present (grad populated)"
assert "layer0.bias" in result, "layer0.bias should be present (grad populated)"
assert "layer1.weight" not in result, f"layer1.weight should be skipped (grad=None): {result.keys()}"
assert "layer1.bias" not in result, f"layer1.bias should be skipped (grad=None): {result.keys()}"
print("PASS")
""".trimIndent())
  }

  @Test
  fun `ifed dump_params on empty model returns empty dict`() {
    installPythonModules(tmpDir)
    assertExits0(tmpDir, """
import sys
sys.path.insert(0, ".")
import torch
import torch.nn as nn
from ifed import FederatedModel, Flow, Optimizer, dump_params

class NoParamModule(FederatedModel):
    def __init__(self):
        super().__init__(
            flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.01)),
            batch_size=1,
        )

    def forward(self, x):
        return x

model = NoParamModule()
result = dump_params(model)
assert result == {}, f"Expected empty dict, got {result}"
print("PASS")
""".trimIndent())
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
        ifed.load_params(self, state.params)

    def dump(self) -> AgentState:
        return AgentState(params=ifed.dump_params(self), metrics={})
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
from ifed_compiler.frozen import _detect_frozen_param_prefixes, _is_frozen
helper_model = model_class()
prefixes, exacts = _detect_frozen_param_prefixes(helper_model)
param_paths = [n for n, _ in helper_model.named_parameters()
               if not _is_frozen(n, prefixes, exacts)]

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
        "load_params": cp_rewriter._LoadMacro(param_paths),
        "dump_params": cp_rewriter._DumpMacro(param_paths, use_grads=False),
    },
    macro_bare=set(),
)
tree = tree.visit(rewriter)
src = tree.code

assert "ifed.load_params" not in src, f"qualified ifed.load_params not rewritten:\n{src}"
assert "ifed.dump_params" not in src, f"qualified ifed.dump_params not rewritten:\n{src}"
assert "fc.weight" in src, f"expected per-param expansion (fc.weight), got:\n{src}"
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
        load_params(self, state.params)

    def dump(self) -> AgentState:
        return AgentState(params=dump_params(self), metrics={"_": 0.0})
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

from ifed_compiler.frozen import _detect_frozen_param_prefixes, _is_frozen
helper_model = model_class()
prefixes, exacts = _detect_frozen_param_prefixes(helper_model)
param_paths = [n for n, _ in helper_model.named_parameters()
               if not _is_frozen(n, prefixes, exacts)]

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
        "load_params": cp_rewriter._LoadMacro(param_paths),
        "dump_params": cp_rewriter._DumpMacro(param_paths, use_grads=False),
    },
    macro_bare={"load_params", "dump_params"},
)
tree = tree.visit(rewriter)
src = tree.code

assert "load_params(self" not in src, f"bare load_params(self,...) not rewritten:\n{src}"
assert "dump_params(self" not in src, f"bare dump_params(self) not rewritten:\n{src}"
assert "fc.weight" in src, f"expected per-param expansion (fc.weight), got:\n{src}"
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
        load_params(self, state.params)

    def dump(self) -> AgentState:
        return AgentState(params=dump_params(self), metrics={"_": 0.0})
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
