package org.jetbrains.ifed.tool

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
class IfedPyHelpersTest {

  @TempDir
  lateinit var tmpDir: Path

  private val python: String by lazy {
    val venvDir = requireNotNull(System.getProperty("pytorch.test.venv")) {
      "pytorch.test.venv system property not set; run via Gradle `:tool:test`"
    }
    Path.of(venvDir, "bin", "python").toString()
  }

  private fun installPythonModules(dir: Path) {
    for (name in listOf("ifed.py", "compile_plan.py", "builder_template.py.tmpl")) {
      val content = javaClass.classLoader.getResourceAsStream(name)
        ?: error("$name not found on classpath")
      Files.write(dir.resolve(name), content.readBytes())
    }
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
from ifed import _coalesce_prefixes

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
from ifed import _coalesce_prefixes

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
from ifed import _coalesce_prefixes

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
from ifed import _coalesce_prefixes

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
from ifed import _coalesce_prefixes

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
from ifed import _coalesce_prefixes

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
from ifed import _coalesce_prefixes

frozen = ["ref_model.weight", "ref_model.weight", "ref_model.bias"]
all_n  = ["policy.weight", "ref_model.weight", "ref_model.bias"]
prefixes, exacts = _coalesce_prefixes(frozen, all_n)
assert prefixes.count("ref_model.") == 1, f"Duplicate prefix in result: {prefixes!r}"
assert exacts == [], f"Expected [], got {exacts!r}"
""".trimIndent())
  }

  @Test
  fun `coalesce_prefixes rejects an empty frozen name`() {
    // Empty frozen names would collapse into a match-everything prefix.
    installPythonModules(tmpDir)
    assertExitsNonZero(
      tmpDir,
      """
import sys
sys.path.insert(0, ".")
from ifed import _coalesce_prefixes
_coalesce_prefixes([""], ["weight", ""])
""".trimIndent(),
      messageContains = "non-empty",
    )
  }

  @Test
  fun `coalesce_prefixes rejects whitespace-only frozen name`() {
    installPythonModules(tmpDir)
    assertExitsNonZero(
      tmpDir,
      """
import sys
sys.path.insert(0, ".")
from ifed import _coalesce_prefixes
_coalesce_prefixes(["  "], ["weight", "  "])
""".trimIndent(),
      messageContains = "non-blank",
    )
  }

  @Test
  fun `coalesce_prefixes prevents prefix collision between frozen short leaf and trainable long leaf`() {
    // Frozen root-level "w" must NOT prefix-match trainable "weight".
    installPythonModules(tmpDir)
    assertExits0(tmpDir, """
import sys
sys.path.insert(0, ".")
from ifed import _coalesce_prefixes
prefixes, exacts = _coalesce_prefixes(["w"], ["w", "weight"])
assert prefixes == [], f"Expected no prefixes, got {prefixes!r}"
assert exacts == ["w"], f"Expected ['w'] exact, got {exacts!r}"
""".trimIndent())
  }

  @Test
  fun `detect_loss_context_param finds context param immediately after output`() {
    installPythonModules(tmpDir)
    assertExits0(tmpDir, """
import sys, torch, torch.nn as nn
sys.path.insert(0, ".")
from dataclasses import dataclass
from ifed import Dataset, field

@dataclass
class Ctx:
    adv: torch.Tensor

class DS(Dataset):
    x = field(float)

class StdOrderModel(nn.Module):
    def forward(self, data: DS) -> torch.Tensor:
        return data.x
    def loss(self, output: torch.Tensor, ctx: Ctx, data: DS) -> torch.Tensor:
        return output.mean()

from compile_plan import _detect_loss_context_param
param_name, cls = _detect_loss_context_param(StdOrderModel, Ctx)
assert param_name == "ctx", f"Expected param 'ctx', got {param_name!r}"
assert cls is Ctx, f"Expected Ctx class, got {cls!r}"
""".trimIndent())
  }

  @Test
  fun `detect_loss_context_param rejects context param that appears after a dataset param`() {
    // Context must be at position 2; otherwise C++ misaligns positional args.
    installPythonModules(tmpDir)
    assertExitsNonZero(
      tmpDir,
      """
import sys, torch, torch.nn as nn
sys.path.insert(0, ".")
from dataclasses import dataclass
from ifed import Dataset, field

@dataclass
class Ctx:
    adv: torch.Tensor

class DS(Dataset):
    x = field(float)

class ReorderedModel(nn.Module):
    def forward(self, data: DS) -> torch.Tensor:
        return data.x
    def loss(self, output: torch.Tensor, data: DS, ctx: Ctx) -> torch.Tensor:
        return output.mean()

from compile_plan import _detect_loss_context_param
_detect_loss_context_param(ReorderedModel, Ctx)
""".trimIndent(),
      messageContains = "ValueError",
    )
  }

  @Test
  fun `detect_loss_context_param returns None when loss has no context param (supervised)`() {
    installPythonModules(tmpDir)
    assertExits0(tmpDir, """
import sys, torch, torch.nn as nn
sys.path.insert(0, ".")
from ifed import Dataset, field

class DS(Dataset):
    x = field(float)

class SupervisedModel(nn.Module):
    def forward(self, data: DS) -> torch.Tensor:
        return data.x
    def loss(self, output: torch.Tensor, data: DS) -> torch.Tensor:
        return output.mean()

from compile_plan import _detect_loss_context_param
param_name, cls = _detect_loss_context_param(SupervisedModel, None)
assert param_name is None, f"Expected None for supervised loss, got {param_name!r}"
assert cls is None, f"Expected None class, got {cls!r}"
""".trimIndent())
  }

  @Test
  fun `get_preprocess_return_class returns None when model lacks preprocess`() {
    installPythonModules(tmpDir)
    assertExits0(tmpDir, """
import sys, torch, torch.nn as nn
sys.path.insert(0, ".")
from ifed import Dataset, field, _get_preprocess_return_class

class DS(Dataset):
    x = field(float)

class SupervisedModel(nn.Module):
    def forward(self, data: DS) -> torch.Tensor:
        return data.x
    def loss(self, output: torch.Tensor, data: DS) -> torch.Tensor:
        return output.mean()

result = _get_preprocess_return_class(SupervisedModel)
assert result is None, f"Expected None for model without preprocess(), got {result!r}"
""".trimIndent())
  }

  @Test
  fun `get_preprocess_return_class returns the annotated class when preprocess is present`() {
    installPythonModules(tmpDir)
    assertExits0(tmpDir, """
import sys, torch, torch.nn as nn
sys.path.insert(0, ".")
from dataclasses import dataclass
from ifed import Dataset, field, _get_preprocess_return_class

class DS(Dataset):
    x = field(float)

@dataclass
class Ctx:
    adv: torch.Tensor

class RLModel(nn.Module):
    def preprocess(self, data: DS) -> Ctx:
        return Ctx(adv=data.x)
    def forward(self, data: DS) -> torch.Tensor:
        return data.x
    def loss(self, output: torch.Tensor, ctx: Ctx, data: DS) -> torch.Tensor:
        return output.mean()

result = _get_preprocess_return_class(RLModel)
assert result is Ctx, f"Expected Ctx class, got {result!r}"
""".trimIndent())
  }

  @Test
  fun `inspect_preprocess fails when preprocess return class is not a dataclass`() {
    installPythonModules(tmpDir)
    val (code, output) = runPython(tmpDir, """
import sys, torch, torch.nn as nn
sys.path.insert(0, ".")
from ifed import Dataset, field

class DS(Dataset):
    x = field(float)

class NotADataclassCtx:
    adv: torch.Tensor

class BadModel(nn.Module):
    def preprocess(self, data: DS) -> NotADataclassCtx:
        c = NotADataclassCtx()
        c.adv = data.x
        return c
    def forward(self, data: DS) -> torch.Tensor:
        return data.x
    def loss(self, output: torch.Tensor, ctx: NotADataclassCtx, data: DS) -> torch.Tensor:
        return output.mean()

from compile_plan import _inspect_preprocess
try:
    _inspect_preprocess(BadModel)
    print("ERROR: expected ValueError but no exception raised")
    exit(1)
except ValueError as e:
    msg = str(e)
    if "@dataclass" not in msg:
        print(f"ERROR: error message does not mention @dataclass: {e!r}")
        exit(1)
    print("OK: got expected ValueError about missing @dataclass")
    exit(0)
""".trimIndent())
    assertEquals(0, code, "Script failed unexpectedly:\n$output")
    assertContains(output, "OK")
  }

  @Test
  fun `inspect_preprocess returns None when model has no preprocess method`() {
    installPythonModules(tmpDir)
    assertExits0(tmpDir, """
import sys, torch, torch.nn as nn
sys.path.insert(0, ".")
from ifed import Dataset, field, FederateConfig, Optimizer

class Train(Dataset):
    x = field(float)

class SimpleModel(nn.Module):
    def forward(self, data: Train) -> torch.Tensor:
        return data.x
    def loss(self, output: torch.Tensor, data: Train) -> torch.Tensor:
        return output.mean()

from compile_plan import _inspect_preprocess
result = _inspect_preprocess(SimpleModel)
assert result is None, f"Expected None for model without preprocess(), got {result!r}"
""".trimIndent())
  }

  @Test
  fun `inspect_preprocess fails when preprocess has zero dataset params`() {
    installPythonModules(tmpDir)
    val (code, output) = runPython(tmpDir, """
import sys, torch, torch.nn as nn
sys.path.insert(0, ".")
from dataclasses import dataclass
from ifed import Dataset, field, FederateConfig, Optimizer

@dataclass
class Ctx:
    adv: torch.Tensor

class BadModel(nn.Module):
    def preprocess(self) -> Ctx:
        return Ctx(adv=torch.tensor(0.0))
    def forward(self, x: torch.Tensor) -> torch.Tensor:
        return x
    def loss(self, output: torch.Tensor) -> torch.Tensor:
        return output.mean()

from compile_plan import _inspect_preprocess
try:
    _inspect_preprocess(BadModel)
    print("ERROR: expected ValueError but no exception raised")
    exit(1)
except ValueError as e:
    msg = str(e).lower()
    if "dataset" not in msg and "parameter" not in msg and "preprocess" not in msg:
        print(f"ERROR: error message does not describe the problem: {e!r}")
        exit(1)
    print("OK: got expected ValueError")
    exit(0)
""".trimIndent())
    assertEquals(0, code, "Script failed unexpectedly:\n$output")
    assertContains(output, "OK")
  }

  @Test
  fun `inspect_preprocess fails when preprocess return type is not a dataclass`() {
    installPythonModules(tmpDir)
    val (code, output) = runPython(tmpDir, """
import sys, torch, torch.nn as nn
sys.path.insert(0, ".")
from ifed import Dataset, field, FederateConfig, Optimizer

class Train(Dataset):
    x = field(float)

class BadReturnModel(nn.Module):
    def preprocess(self, data: Train) -> int:
        return 42
    def forward(self, x: torch.Tensor) -> torch.Tensor:
        return x
    def loss(self, output: torch.Tensor) -> torch.Tensor:
        return output.mean()

from compile_plan import _inspect_preprocess
try:
    _inspect_preprocess(BadReturnModel)
    print("ERROR: expected ValueError but no exception raised")
    exit(1)
except ValueError as e:
    msg = str(e)
    if "@dataclass" not in msg:
        print(f"ERROR: error message does not mention @dataclass: {e!r}")
        exit(1)
    print("OK: got expected ValueError about non-dataclass return type")
    exit(0)
""".trimIndent())
    assertEquals(0, code, "Script failed unexpectedly:\n$output")
    assertContains(output, "OK")
  }

  @Test
  fun `inspect_preprocess fails when preprocess has unannotated param`() {
    installPythonModules(tmpDir)
    val (code, output) = runPython(tmpDir, """
import sys, torch, torch.nn as nn
sys.path.insert(0, ".")
from dataclasses import dataclass
from ifed import Dataset, field, FederateConfig, Optimizer

@dataclass
class Ctx:
    adv: torch.Tensor

class Train(Dataset):
    x = field(float)

class UnannotatedModel(nn.Module):
    def preprocess(self, data) -> Ctx:  # 'data' has no type annotation
        return Ctx(adv=torch.tensor(0.0))
    def forward(self, x: torch.Tensor) -> torch.Tensor:
        return x
    def loss(self, output: torch.Tensor) -> torch.Tensor:
        return output.mean()

from compile_plan import _inspect_preprocess
try:
    _inspect_preprocess(UnannotatedModel)
    print("ERROR: expected ValueError but no exception raised")
    exit(1)
except ValueError as e:
    msg = str(e).lower()
    if "annotation" not in msg and "type" not in msg:
        print(f"ERROR: error message does not mention annotation: {e!r}")
        exit(1)
    print("OK: got expected ValueError about missing annotation")
    exit(0)
""".trimIndent())
    assertEquals(0, code, "Script failed unexpectedly:\n$output")
    assertContains(output, "OK")
  }

  @Test
  fun `inspect_preprocess fails when preprocess return type has no annotation`() {
    installPythonModules(tmpDir)
    val (code, output) = runPython(tmpDir, """
import sys, torch, torch.nn as nn
sys.path.insert(0, ".")
from ifed import Dataset, field, FederateConfig, Optimizer

class Train(Dataset):
    x = field(float)

class NoReturnModel(nn.Module):
    def preprocess(self, data: Train):  # no return annotation
        pass
    def forward(self, x: torch.Tensor) -> torch.Tensor:
        return x
    def loss(self, output: torch.Tensor) -> torch.Tensor:
        return output.mean()

from compile_plan import _inspect_preprocess
try:
    _inspect_preprocess(NoReturnModel)
    print("ERROR: expected ValueError but no exception raised")
    exit(1)
except ValueError as e:
    msg = str(e).lower()
    if "return" not in msg and "annotation" not in msg:
        print(f"ERROR: error message does not mention return type: {e!r}")
        exit(1)
    print("OK: got expected ValueError about missing return annotation")
    exit(0)
""".trimIndent())
    assertEquals(0, code, "Script failed unexpectedly:\n$output")
    assertContains(output, "OK")
  }

  @Test
  fun `inspect_preprocess correctly identifies dataset params from multiple context-annotated classes`() {
    installPythonModules(tmpDir)
    assertExits0(tmpDir, """
import sys, torch, torch.nn as nn
sys.path.insert(0, ".")
from dataclasses import dataclass
from ifed import Dataset, field, FederateConfig, Optimizer

@dataclass
class CtxA:
    a: torch.Tensor

@dataclass
class CtxB:
    b: torch.Tensor

class Train(Dataset):
    x = field(float)

class MultiCtxModel(nn.Module):
    def preprocess(self, data: Train) -> CtxA:
        return CtxA(a=data.x)
    def forward(self, data: Train) -> torch.Tensor:
        return data.x
    def loss(self, output: torch.Tensor, ctx: CtxA, data: Train) -> torch.Tensor:
        return output.mean()

from compile_plan import _inspect_preprocess
info = _inspect_preprocess(MultiCtxModel)
assert info is not None, "Expected preprocess info, got None"
assert info["context_class"] is CtxA, f"Expected CtxA, got {info['context_class']!r}"
assert info["context_fields"] == ["a"], f"Expected ['a'], got {info['context_fields']!r}"
ds_names = [ds.__name__ for _, ds in info["dataset_params"]]
assert ds_names == ["Train"], f"Expected ['Train'], got {ds_names!r}"
""".trimIndent())
  }

  @Test
  fun `inspect_preprocess collects multiple Dataset-typed parameters in order`() {
    installPythonModules(tmpDir)
    assertExits0(tmpDir, """
import sys, torch, torch.nn as nn
sys.path.insert(0, ".")
from dataclasses import dataclass
from ifed import Dataset, field, FederateConfig, Optimizer

class Trajectory(Dataset):
    obs = field(float)

class Baseline(Dataset):
    state_value = field(float)

@dataclass
class Ctx:
    advantage: torch.Tensor

class MultiDsModel(nn.Module):
    def preprocess(self, traj: Trajectory, aux: Baseline) -> Ctx:
        return Ctx(advantage=traj.obs - aux.state_value)
    def forward(self, data: Trajectory) -> torch.Tensor:
        return data.obs
    def loss(self, output: torch.Tensor, ctx: Ctx, data: Trajectory) -> torch.Tensor:
        return output.mean()

from compile_plan import _inspect_preprocess
info = _inspect_preprocess(MultiDsModel)
assert info is not None, "Expected preprocess info, got None"
ds_names = [ds.__name__ for _, ds in info["dataset_params"]]
assert ds_names == ["Trajectory", "Baseline"], f"Expected ['Trajectory', 'Baseline'], got {ds_names!r}"
param_names = [pname for pname, _ in info["dataset_params"]]
assert param_names == ["traj", "aux"], f"Expected ['traj', 'aux'], got {param_names!r}"
""".trimIndent())
  }

  @Test
  fun `eager build_config_json accepts dataset only referenced by preprocess`() {
    installPythonModules(tmpDir)
    assertExits0(tmpDir, """
import sys, torch, torch.nn as nn
sys.path.insert(0, ".")
from dataclasses import dataclass
from ifed import Dataset, field, FederateConfig, Flow, Optimizer, _build_config_json

class Trajectory(Dataset):
    obs = field(float)

class Baseline(Dataset):
    state_value = field(float)

@dataclass
class Ctx:
    advantage: torch.Tensor

class MultiDsModel(nn.Module):
    def preprocess(self, traj: Trajectory, aux: Baseline) -> Ctx:
        return Ctx(advantage=traj.obs - aux.state_value)
    def forward(self, data: Trajectory) -> torch.Tensor:
        return data.obs
    def loss(self, output: torch.Tensor, ctx: Ctx, data: Trajectory) -> torch.Tensor:
        return output.mean()
    @staticmethod
    def federate() -> FederateConfig:
        return FederateConfig(flow=Flow.Train(optimizer=Optimizer.Adam(lr=1e-3)))

cfg_json = _build_config_json(
    MultiDsModel,
    MultiDsModel.federate(),
    {"Trajectory": [], "Baseline": []},
)
assert "datasets" in cfg_json, f"Missing datasets section: {cfg_json!r}"
ds_keys = sorted(cfg_json["datasets"].keys())
assert ds_keys == ["Baseline", "Trajectory"], f"Expected both datasets registered, got {ds_keys!r}"
# forward_params should still only list datasets used by forward(), not Baseline.
assert cfg_json["forward_params"] == ["Trajectory"], f"forward_params should not include Baseline: {cfg_json['forward_params']!r}"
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
from ifed import FederateConfig, Flow, Optimizer, dump_params

torch.manual_seed(42)

class M(nn.Module):
    def __init__(self):
        super().__init__()
        self.fc = nn.Linear(3, 2)

    @staticmethod
    def federate():
        return FederateConfig(flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.01)))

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
from ifed import FederateConfig, Flow, dump_params

torch.manual_seed(42)

class M(nn.Module):
    def __init__(self):
        super().__init__()
        self.fc = nn.Linear(3, 2, bias=False)

    @staticmethod
    def federate():
        return FederateConfig(flow=Flow.Train(optimizer=None))  # FedSGD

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
from ifed import FederateConfig, Flow, dump_params

torch.manual_seed(42)

class M(nn.Module):
    def __init__(self):
        super().__init__()
        self.fc = nn.Linear(3, 2)

    @staticmethod
    def federate():
        return FederateConfig(flow=Flow.Evaluate())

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
from ifed import FederateConfig, Flow, dump_params

torch.manual_seed(42)

class M(nn.Module):
    def __init__(self):
        super().__init__()
        self.layer0 = nn.Linear(3, 4)
        self.layer1 = nn.Linear(4, 2)

    @staticmethod
    def federate():
        return FederateConfig(flow=Flow.Train(optimizer=None))  # FedSGD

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
from ifed import FederateConfig, Flow, Optimizer, dump_params

class NoParamModule(nn.Module):
    @staticmethod
    def federate():
        return FederateConfig(flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.01)))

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
from ifed import Dataset, field, FederateConfig, Flow, Optimizer

class AgentState(NamedTuple):
    params: Dict[str, torch.Tensor]
    metrics: Dict[str, float]

class Xs(Dataset):
    x = field(float)

class M(nn.Module):
    def __init__(self):
        super().__init__()
        self.fc = nn.Linear(1, 1)

    def forward(self, data: Xs) -> torch.Tensor:
        return self.fc(data.x.unsqueeze(-1))

    def loss(self, output: torch.Tensor, data: Xs) -> torch.Tensor:
        return output.sum()

    def load(self, state: AgentState) -> None:
        ifed.load_params(self, state.params)

    def dump(self) -> AgentState:
        return AgentState(params=ifed.dump_params(self), metrics={})

    @staticmethod
    def federate() -> FederateConfig:
        return FederateConfig(flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.01)))
""".trimIndent())
    assertExits0(tmpDir, """
import sys
sys.path.insert(0, ".")
import importlib.util
import ast

# Load compile_plan.py to invoke its rewriter machinery directly.
spec = importlib.util.spec_from_file_location("compile_plan", "compile_plan.py")
cp = importlib.util.module_from_spec(spec)
spec.loader.exec_module(cp)

# Load the plan module (also registers as sys.modules["plan"]).
plan = cp._load_plan("${planFile.toAbsolutePath()}")
model_class = cp.find_model_class(plan)

# _detect_ifed_import_context must surface the alias from `import ifed`.
ifed_aliases, bare_imported = cp._detect_ifed_import_context(model_class)
assert "ifed" in ifed_aliases, f"Expected 'ifed' in aliases, got {ifed_aliases!r}"
assert not bare_imported, f"Expected no bare imports, got {bare_imported!r}"

# _generate_wrapper triggers the rewriter; if the rewriter fails to recognize
# the qualified form the wrapper source still contains `ifed.load_params` /
# `ifed.dump_params` text, which would fail to TorchScript-script later.
# Inspect the rewritten source instead of going all the way to script-time.
import torch
fwd_bindings = cp._inspect_dataset_params(model_class.forward)
loss_bindings = cp._inspect_dataset_params(model_class.loss)
config = model_class.federate()

from ifed import _detect_frozen_param_prefixes, _is_frozen
helper_model = model_class()
prefixes, exacts = _detect_frozen_param_prefixes(helper_model)
param_paths = [n for n, _ in helper_model.named_parameters()
               if not _is_frozen(n, prefixes, exacts)]

import textwrap
class_source = textwrap.dedent(cp._get_class_source(model_class))
tree = ast.parse(class_source)
rewriter = cp.PlanRewriter(
    erased_params={},
    erased_returns={},
    constants={},
    const_types={},
    qualifiers={"ifed"},
    macros={
        "load_params": cp._LoadMacro(param_paths),
        "dump_params": cp._DumpMacro(param_paths, use_grads=False),
    },
    macro_bare=set(),
)
tree = rewriter.visit(tree)
ast.fix_missing_locations(tree)
src = ast.unparse(tree)

# After rewriting, the qualified call sites must be gone.
assert "ifed.load_params" not in src, f"qualified ifed.load_params not rewritten:\n{src}"
assert "ifed.dump_params" not in src, f"qualified ifed.dump_params not rewritten:\n{src}"
# And the rewriter must have inserted per-parameter copy_ statements.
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
from ifed import Dataset, field, FederateConfig, Flow, Optimizer, load_params, dump_params

class AgentState(NamedTuple):
    params: Dict[str, torch.Tensor]
    metrics: Dict[str, float]

class Xs(Dataset):
    x = field(float)

class M(nn.Module):
    def __init__(self):
        super().__init__()
        self.fc = nn.Linear(1, 1)

    def forward(self, data: Xs) -> torch.Tensor:
        return self.fc(data.x.unsqueeze(-1))

    def loss(self, output: torch.Tensor, data: Xs) -> torch.Tensor:
        return output.sum()

    def load(self, state: AgentState) -> None:
        load_params(self, state.params)

    def dump(self) -> AgentState:
        return AgentState(params=dump_params(self), metrics={"_": 0.0})

    @staticmethod
    def federate() -> FederateConfig:
        return FederateConfig(flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.01)))
""".trimIndent())
    assertExits0(tmpDir, """
import sys
sys.path.insert(0, ".")
import importlib.util
import ast

spec = importlib.util.spec_from_file_location("compile_plan", "compile_plan.py")
cp = importlib.util.module_from_spec(spec)
spec.loader.exec_module(cp)

plan = cp._load_plan("${planFile.toAbsolutePath()}")
model_class = cp.find_model_class(plan)

# _detect_ifed_import_context must surface the bare-imported names.
ifed_aliases, bare_imported = cp._detect_ifed_import_context(model_class)
assert "load_params" in bare_imported, f"Expected 'load_params' in bare_imported, got {bare_imported!r}"
assert "dump_params" in bare_imported, f"Expected 'dump_params' in bare_imported, got {bare_imported!r}"

from ifed import _detect_frozen_param_prefixes, _is_frozen
helper_model = model_class()
prefixes, exacts = _detect_frozen_param_prefixes(helper_model)
param_paths = [n for n, _ in helper_model.named_parameters()
               if not _is_frozen(n, prefixes, exacts)]

import textwrap
class_source = textwrap.dedent(cp._get_class_source(model_class))
tree = ast.parse(class_source)
rewriter = cp.PlanRewriter(
    erased_params={},
    erased_returns={},
    constants={},
    const_types={},
    qualifiers=set(),
    macros={
        "load_params": cp._LoadMacro(param_paths),
        "dump_params": cp._DumpMacro(param_paths, use_grads=False),
    },
    macro_bare={"load_params", "dump_params"},
)
tree = rewriter.visit(tree)
ast.fix_missing_locations(tree)
src = ast.unparse(tree)

# After rewriting, the bare call sites must be expanded.
# Note: the substring "load_params" / "dump_params" might still appear in
# the method signature `def load(self, state: AgentState)` — we look for
# the call pattern instead.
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
from ifed import FederateConfig, Flow, Optimizer

class ModelA(nn.Module):
    def __init__(self):
        super().__init__()
        self.fc = nn.Linear(1, 1)
    def forward(self, x: torch.Tensor) -> torch.Tensor:
        return self.fc(x)
    @staticmethod
    def federate() -> FederateConfig:
        return FederateConfig(flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.01)))

class ModelB(nn.Module):
    def __init__(self):
        super().__init__()
        self.fc = nn.Linear(1, 1)
    def forward(self, x: torch.Tensor) -> torch.Tensor:
        return self.fc(x)
    @staticmethod
    def federate() -> FederateConfig:
        return FederateConfig(flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.01)))
""".trimIndent())
    assertExitsNonZero(tmpDir, """
import sys
sys.path.insert(0, ".")
import importlib.util

spec = importlib.util.spec_from_file_location("compile_plan", "compile_plan.py")
cp = importlib.util.module_from_spec(spec)
spec.loader.exec_module(cp)

plan = cp._load_plan("${planFile.toAbsolutePath()}")
cp.detect(plan)
""".trimIndent(), "multiple")
  }

  @Test
  fun `is_field_bearing returns fields for Dataset subclass and dataclass`() {
    installPythonModules(tmpDir)
    assertExits0(tmpDir, """
import sys
sys.path.insert(0, ".")
import importlib.util

spec = importlib.util.spec_from_file_location("compile_plan", "compile_plan.py")
cp = importlib.util.module_from_spec(spec)
spec.loader.exec_module(cp)

from ifed import Dataset, field
from dataclasses import dataclass
import torch

class MyDs(Dataset):
    a = field(float)
    b = field(int)

@dataclass
class MyCtx:
    x: torch.Tensor
    y: torch.Tensor

# Dataset subclass detected via _get_fields
ds_fields = cp._is_field_bearing(MyDs)
assert ds_fields == {"a", "b"}, f"Expected {{'a', 'b'}}, got {ds_fields}"

# @dataclass detected via dataclasses.is_dataclass
ctx_fields = cp._is_field_bearing(MyCtx)
assert ctx_fields == {"x", "y"}, f"Expected {{'x', 'y'}}, got {ctx_fields}"

# Plain type returns None
assert cp._is_field_bearing(int) is None
assert cp._is_field_bearing(torch.Tensor) is None

print("PASS")
""".trimIndent())
  }

  @Test
  fun `is_foldable_enum detects IntEnum and IntFlag`() {
    installPythonModules(tmpDir)
    assertExits0(tmpDir, """
import sys
sys.path.insert(0, ".")
import importlib.util

spec = importlib.util.spec_from_file_location("compile_plan", "compile_plan.py")
cp = importlib.util.module_from_spec(spec)
spec.loader.exec_module(cp)

from enum import IntEnum, IntFlag

class Color(IntEnum):
    RED = 1
    GREEN = 2
    BLUE = 3

class Flags(IntFlag):
    A = 1
    B = 2

# IntEnum
result = cp._is_foldable_enum(Color)
assert result == {"RED": 1, "GREEN": 2, "BLUE": 3}, f"got {result}"

# IntFlag (separate from IntEnum in Python 3.11+)
result = cp._is_foldable_enum(Flags)
assert result is not None, f"IntFlag not detected"
assert result["A"] == 1 and result["B"] == 2

# Non-enum returns None
assert cp._is_foldable_enum(int) is None
assert cp._is_foldable_enum(str) is None

print("PASS")
""".trimIndent())
  }

  @Test
  fun `PlanRewriter erases Dataset params in any method, not just forward and loss`() {
    installPythonModules(tmpDir)
    assertExits0(tmpDir, """
import sys
sys.path.insert(0, ".")
import importlib.util
import ast

spec = importlib.util.spec_from_file_location("compile_plan", "compile_plan.py")
cp = importlib.util.module_from_spec(spec)
spec.loader.exec_module(cp)

source = '''
class M(nn.Module):
    def custom_method(self, data: Iris) -> torch.Tensor:
        return data.sepal_length + data.petal_width
'''

tree = ast.parse(source)
rewriter = cp.PlanRewriter(
    erased_params={"data": {"sepal_length", "petal_width"}},
    erased_returns={},
    constants={},
    const_types={},
    qualifiers=set(),
    macros={},
    macro_bare=set(),
)
tree = rewriter.visit(tree)
ast.fix_missing_locations(tree)
src = ast.unparse(tree)

assert "Dict[str, torch.Tensor]" in src, f"annotation not erased:\n{src}"
assert "data.sepal_length" not in src, f"dot-access not rewritten:\n{src}"
assert "data.petal_width" not in src, f"dot-access not rewritten:\n{src}"
assert "'sepal_length'" in src or '"sepal_length"' in src, f"subscript not found:\n{src}"
assert "'petal_width'" in src or '"petal_width"' in src, f"subscript not found:\n{src}"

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
import ast

spec = importlib.util.spec_from_file_location("compile_plan", "compile_plan.py")
cp = importlib.util.module_from_spec(spec)
spec.loader.exec_module(cp)

source = '''
class M(nn.Module):
    def forward(self, mode: AggMode) -> torch.Tensor:
        if mode == AggMode.MEAN:
            return torch.tensor(0)
        return torch.tensor(1)
'''

tree = ast.parse(source)
rewriter = cp.PlanRewriter(
    erased_params={},
    erased_returns={},
    constants={"AggMode": {"MEAN": 0, "MEDIAN": 1}},
    const_types={"AggMode": "int"},
    qualifiers=set(),
    macros={},
    macro_bare=set(),
)
tree = rewriter.visit(tree)
ast.fix_missing_locations(tree)
src = ast.unparse(tree)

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
from ifed import Dataset, field, FederateConfig, Flow, Optimizer, EvalStage, load_params, dump_params

class MyMode(IntEnum):
    FAST = 10
    SLOW = 20

class AgentState(NamedTuple):
    params: Dict[str, torch.Tensor]
    metrics: Dict[str, float]

class Xs(Dataset):
    x = field(float)

class M(nn.Module):
    def __init__(self):
        super().__init__()
        self.fc = nn.Linear(1, 1)

    def forward(self, data: Xs) -> torch.Tensor:
        return self.fc(data.x.unsqueeze(-1))

    def loss(self, output: torch.Tensor, data: Xs) -> torch.Tensor:
        return output.sum()

    def load(self, state: AgentState) -> None:
        load_params(self, state.params)

    def dump(self) -> AgentState:
        return AgentState(params=dump_params(self), metrics={"_": 0.0})

    @staticmethod
    def federate() -> FederateConfig:
        return FederateConfig(flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.01)))
""".trimIndent())
    assertExits0(tmpDir, """
import sys
sys.path.insert(0, ".")
import importlib.util

spec = importlib.util.spec_from_file_location("compile_plan", "compile_plan.py")
cp = importlib.util.module_from_spec(spec)
spec.loader.exec_module(cp)

plan = cp._load_plan("${planFile.toAbsolutePath()}")

constants, const_types = cp._discover_enums(plan)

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
