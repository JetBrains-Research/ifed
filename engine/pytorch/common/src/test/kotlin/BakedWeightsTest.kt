package org.jetbrains.ifed.engine.pytorch.common

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Tests for baking external weights into model.pt via torch.load in nn.Module.__init__. */
class BakedWeightsTest {

  companion object {
    val venvDir: Path = Path.of(
      System.getProperty("pytorch.test.venv")
        ?: error("pytorch.test.venv system property not set — run tests via ./gradlew :engine:pytorch:common:test")
    )

    val python: String get() = venvDir.resolve("bin/python").toString()

    private val PLAN_PY = """
import torch
import torch.nn as nn
from pathlib import Path
from ifed import Dataset, field, FederateConfig, Optimizer

class Tiny(Dataset):
    x = field(float)
    y = field(float)

class TestModel(nn.Module):
    def __init__(self):
        super().__init__()
        self.policy = nn.Linear(1, 1)
        # Loading via torch.load relative to plan.py's directory bakes the
        # weights into model.pt at compile time.
        self.frozen = nn.Linear(1, 1)
        self.frozen.load_state_dict(torch.load("ref.pt", weights_only=True))
        for p in self.frozen.parameters():
            p.requires_grad_(False)

    def forward(self, data: Tiny) -> torch.Tensor:
        return self.policy(data.x.unsqueeze(1))

    def loss(self, output: torch.Tensor, data: Tiny) -> torch.Tensor:
        return ((output.squeeze() - data.y) ** 2).mean()

    @staticmethod
    def federate() -> FederateConfig:
        return FederateConfig(optimizer=Optimizer.Sgd(lr=0.01), batch_size=1, local_epochs=1)
""".trimIndent()

    private val MAKE_REF_PT = """
import torch
import torch.nn as nn
torch.manual_seed(42)
ref = nn.Linear(1, 1)
torch.save(ref.state_dict(), "ref.pt")
state = ref.state_dict()
print("weight:", state["weight"].item())
print("bias:", state["bias"].item())
""".trimIndent()
  }

  /** Run a Python process in [workDir] with [args]; return (stdout+stderr, exit). */
  private fun runPython(workDir: Path, vararg args: String): Pair<String, Int> {
    val cmd = listOf(python) + args.toList()
    val proc = ProcessBuilder(cmd)
      .directory(workDir.toFile())
      .redirectErrorStream(true)
      .start()
    val out = proc.inputStream.bufferedReader().readText()
    return out to proc.waitFor()
  }

  /** Write [script] to a temporary file in [workDir] and run it. */
  private fun runScript(workDir: Path, script: String): Pair<String, Int> {
    val file = workDir.resolve("_test_script.py")
    file.writeText(script)
    return runPython(workDir, file.toString())
  }

  /** Parse "weight: X" / "bias: Y" lines from [stdout] into a map. */
  private fun parseRefWeights(stdout: String): Map<String, Double> {
    val result = mutableMapOf<String, Double>()
    for (line in stdout.lines()) {
      val t = line.trim()
      when {
        t.startsWith("weight:") -> result["weight"] = t.removePrefix("weight:").trim().toDouble()
        t.startsWith("bias:")   -> result["bias"]   = t.removePrefix("bias:").trim().toDouble()
      }
    }
    return result
  }

  /** Write plan.py + ref.pt into [planDir] and compile via PytorchCompiler. */
  private fun buildPlan(planDir: Path, outputDir: Path): PytorchCompiler.CompileResult {
    planDir.resolve("plan.py").writeText(PLAN_PY)
    return PytorchCompiler.compile(
      venvDir = venvDir,
      planPy = planDir.resolve("plan.py"),
      outputDir = outputDir,
      exportWeights = false,
      extractConfig = true,
    )
  }

  @Test
  fun `compile bakes weights loaded relative to plan __file__`(
    @TempDir planDir: Path,
    @TempDir outputDir: Path,
  ) {
    val (makeOut, makeExit) = runScript(planDir, MAKE_REF_PT)
    assertEquals(0, makeExit, "ref.pt creation failed:\n$makeOut")
    assertTrue(planDir.resolve("ref.pt").toFile().exists(), "ref.pt must exist")

    val result = buildPlan(planDir, outputDir)

    assertTrue(result.modelPt.toFile().exists(), "model.pt must be produced")
    assertTrue(result.modelPt.toFile().length() > 100, "model.pt must be a non-trivial file")
    assertEquals("TestModel", result.modelClass, "model class name must be TestModel")
  }

  @Test
  fun `frozen weights baked into model dot pt survive jit load round-trip`(
    @TempDir planDir: Path,
    @TempDir outputDir: Path,
  ) {
    val (makeOut, makeExit) = runScript(planDir, MAKE_REF_PT)
    assertEquals(0, makeExit, "ref.pt creation failed:\n$makeOut")
    val refWeights = parseRefWeights(makeOut)
    assertTrue(refWeights.containsKey("weight"), "make script must print 'weight:' line: $makeOut")
    assertTrue(refWeights.containsKey("bias"),   "make script must print 'bias:' line: $makeOut")

    val result = buildPlan(planDir, outputDir)

    val verifyScript = """
import torch
model = torch.jit.load("${result.modelPt.toAbsolutePath()}")
state = dict(model.state_dict())
expected_weight = ${refWeights["weight"]}
expected_bias   = ${refWeights["bias"]}
actual_weight   = state["frozen.weight"].item()
actual_bias     = state["frozen.bias"].item()
assert abs(actual_weight - expected_weight) < 1e-5, \
    f"frozen.weight mismatch: {actual_weight!r} != {expected_weight!r}"
assert abs(actual_bias - expected_bias) < 1e-5, \
    f"frozen.bias mismatch: {actual_bias!r} != {expected_bias!r}"
print("OK")
""".trimIndent()

    val (verifyOut, verifyExit) = runScript(outputDir, verifyScript)
    assertEquals(0, verifyExit, "weight verification failed:\n$verifyOut")
    assertTrue(verifyOut.trim().contains("OK"), "verification must print OK; got:\n$verifyOut")
  }

  @Test
  fun `extract config includes frozen dot in exclude_param_prefixes`(
    @TempDir planDir: Path,
    @TempDir outputDir: Path,
  ) {
    val (makeOut, makeExit) = runScript(planDir, MAKE_REF_PT)
    assertEquals(0, makeExit, "ref.pt creation failed:\n$makeOut")

    val result = buildPlan(planDir, outputDir)

    val config = assertNotNull(
      result.federateConfig,
      "extractConfig=true must produce a FederateConfigJson"
    )
    assertTrue(
      config.excludeParamPrefixes.any { it == "frozen." },
      "excludeParamPrefixes must contain 'frozen.' but got: ${config.excludeParamPrefixes}"
    )
  }
}
