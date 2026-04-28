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

/**
 * Unit tests for the Python helper functions defined in `ifed.py`:
 * - `_coalesce_prefixes`
 * - `_get_preprocess_return_class` — context type comes from `preprocess()` return
 * - `_detect_loss_context_param` — matches loss param to preprocess return class
 * - `_inspect_preprocess` validation edge cases
 *
 * Each test runs a focused inline Python script via ProcessBuilder, importing
 * ifed.py (and compile_plan.py where needed) from the test's temp directory.
 * The pattern mirrors RLAgentEngineTest's direct-venv approach so these tests
 * can live in the `:tool` module that has `setupPytorchVenv` wired in.
 *
 * Tests are deliberately fast (<5 s each): they run pure Python logic, no
 * TorchScript compilation or model training.
 */
@Timeout(value = 1, unit = TimeUnit.MINUTES)
class IfedPyHelpersTest {

  @TempDir
  lateinit var tmpDir: Path

  // ---------------------------------------------------------------------------
  // Infrastructure helpers
  // ---------------------------------------------------------------------------

  /** Absolute path to the test venv python binary, supplied by the Gradle test task. */
  private val python: String by lazy {
    val venvDir = requireNotNull(System.getProperty("pytorch.test.venv")) {
      "pytorch.test.venv system property not set; run via Gradle `:tool:test`"
    }
    Path.of(venvDir, "bin", "python").toString()
  }

  /**
   * Copies ifed.py and compile_plan.py from the test-class classpath into [dir] so
   * that inline scripts can `import ifed` and `from compile_plan import ...`.
   */
  private fun installPythonModules(dir: Path) {
    for (name in listOf("ifed.py", "compile_plan.py", "builder_template.py.tmpl")) {
      val content = javaClass.classLoader.getResourceAsStream(name)
        ?: error("$name not found on classpath")
      Files.write(dir.resolve(name), content.readBytes())
    }
  }

  /**
   * Runs [script] as a Python file in [dir] using the test venv.
   * Returns (exitCode, combined stdout+stderr).
   */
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

  // ---------------------------------------------------------------------------
  // _coalesce_prefixes edge cases
  // ---------------------------------------------------------------------------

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
    // A top-level parameter with no dot (e.g. "bias") cannot be coalesced into a prefix.
    // After Fix 2 it flows into the EXACT list (never into prefixes) — this way a short
    // frozen leaf cannot accidentally prefix-match a longer trainable param.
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
    // All ref_model.* are frozen -> coalesce to "ref_model." (goes into prefixes list).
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
    // Only ref_model.weight is frozen, ref_model.bias is trainable -> no coalescing.
    // The frozen leaf moves to the exacts list to prevent prefix collisions.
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
    // Both ref_model.* and old_policy.* are fully frozen -> both coalesced, alphabetically.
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
    // ref_model.* fully frozen (coalesced into prefixes), plus one flat "bias"
    // frozen that lives at the root (no dot) -> emitted into exacts.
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
    // If the same frozen leaf appears twice in frozen_names, output must not contain it twice.
    installPythonModules(tmpDir)
    assertExits0(tmpDir, """
import sys
sys.path.insert(0, ".")
from ifed import _coalesce_prefixes

# Simulate a caller that passes duplicated frozen names (should not happen but must be safe).
frozen = ["ref_model.weight", "ref_model.weight", "ref_model.bias"]
all_n  = ["policy.weight", "ref_model.weight", "ref_model.bias"]
prefixes, exacts = _coalesce_prefixes(frozen, all_n)
assert prefixes.count("ref_model.") == 1, f"Duplicate prefix in result: {prefixes!r}"
assert exacts == [], f"Expected [], got {exacts!r}"
""".trimIndent())
  }

  // ---------------------------------------------------------------------------
  // Fix 1/2 regression tests (Phase-6 CRIT-1/CRIT-2/CRIT-3 hardening)
  // ---------------------------------------------------------------------------

  @Test
  fun `coalesce_prefixes rejects an empty frozen name`() {
    // An empty frozen-name would collapse into a match-everything prefix on
    // the C++ side — the whole point of Fix 1. Reject at the Python layer.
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
    // Regression for Fix 2 / CRIT-2: a frozen root-level "w" must NOT be
    // coalesced as the prefix "w" — that would silently hide a trainable
    // "weight" from aggregation. "w" belongs in the exacts list.
    installPythonModules(tmpDir)
    assertExits0(tmpDir, """
import sys
sys.path.insert(0, ".")
from ifed import _coalesce_prefixes
prefixes, exacts = _coalesce_prefixes(["w"], ["w", "weight"])
# Critical: "weight" must not be prefix-matched by "w"
assert prefixes == [], f"Expected no prefixes, got {prefixes!r}"
assert exacts == ["w"], f"Expected ['w'] exact, got {exacts!r}"
""".trimIndent())
  }

  // ---------------------------------------------------------------------------
  // _detect_loss_context_param — atypical orderings
  // ---------------------------------------------------------------------------

  @Test
  fun `detect_loss_context_param finds context param immediately after output`() {
    // Standard order: loss(self, output, ctx: Ctx, data: DS) — ctx is second non-self.
    // We define the model class directly (no exec/textwrap needed) since it only uses
    // types already imported into the script's global namespace.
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
    // Strict ordering: the context param must be at position 2 (immediately
    // after `output`). The C++ training loop wires loss args in a fixed
    // order (output, ctx, *datasets) — a reversed signature silently misaligns
    // positional args and surfaces as a confusing runtime failure. Detect
    // at compile time instead. Fix 3 (post-Phase-5 guardian review).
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
    // 2-arg supervised loss: loss(self, output, data: DS) — no context param at all.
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

  // ---------------------------------------------------------------------------
  // _get_preprocess_return_class — single source of truth for context type
  // ---------------------------------------------------------------------------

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
    // Forgotten @dataclass — common mistake under the new rule (no decorator
    // auto-applies @dataclass anymore). Must surface a clear, actionable error.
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

  // ---------------------------------------------------------------------------
  // _inspect_preprocess validation edge cases
  // ---------------------------------------------------------------------------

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
    // preprocess() with no Dataset-typed parameters must raise a clear ValueError.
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
    // preprocess() returns a plain int — not a @dataclass.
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
    // A preprocess() parameter without a type annotation must be rejected.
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
    // No return type annotation on preprocess() must be rejected.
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
    // When multiple @dataclass classes exist, the one matching the return annotation is used.
    // The dataset params must be detected correctly regardless of the other context class.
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
    // Multi-dataset preprocess: a model declaring `preprocess(self, traj, aux)`
    // with two distinct Dataset types must yield BOTH datasets in dataset_params,
    // in declaration order. This is what compile_plan emits as preprocess_params
    // in config.json and what the C++ training loop iterates per batch.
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
    // Regression test for a bug where _build_config_json (the eager-mode helper
    // backing federate()) only consulted forward/loss signatures when
    // validating dataset kwargs. A dataset referenced ONLY by preprocess() was
    // wrongly rejected as 'not referenced by forward()/loss()'. After the fix,
    // such datasets are accepted and registered in the config under their
    // class name.
    installPythonModules(tmpDir)
    assertExits0(tmpDir, """
import sys, torch, torch.nn as nn
sys.path.insert(0, ".")
from dataclasses import dataclass
from ifed import Dataset, field, FederateConfig, Optimizer, _build_config_json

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
        return FederateConfig(optimizer=Optimizer.Adam(lr=1e-3))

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
}
