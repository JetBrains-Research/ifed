package org.jetbrains.ifed.engine.pytorch.common

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ConverterTest {

  companion object {
    val venvDir: Path = Path.of(
      System.getProperty("pytorch.test.venv")
        ?: error("pytorch.test.venv system property not set — run tests via ./gradlew :engine:pytorch:common:test")
    )

    val python: String get() = venvDir.resolve("bin/python").toString()

    private val PLAN_FREE_FUNCTION_CONVERTER = """
import torch
import torch.nn as nn
from typing import Dict, NamedTuple
from ifed import Dataset, Float, Int, FederateConfig, Flow, Optimizer, load_params, dump_params

class AgentState(NamedTuple):
    params: Dict[str, torch.Tensor]

class Iris(Dataset):
    sepal_length = Float
    species = Int

class Features(Dataset):
    feature = Float
    label = Int

def to_features(source: Iris) -> Features:
    return Features(feature=source.sepal_length, label=source.species)

class Model(nn.Module):
    def __init__(self):
        super().__init__()
        self.fc = nn.Linear(1, 2)

    def forward(self, data: Features) -> torch.Tensor:
        return self.fc(data.feature.unsqueeze(1))

    def loss(self, output: torch.Tensor, data: Features) -> torch.Tensor:
        return torch.nn.functional.cross_entropy(output, data.label.long())

    def load(self, state: AgentState) -> None:
        load_params(self, state.params)

    def dump(self) -> AgentState:
        return AgentState(params=dump_params(self))

    @staticmethod
    def federate() -> FederateConfig:
        return FederateConfig(flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.01), local_epochs=1), batch_size=16)
""".trimIndent()

    private val PLAN_CLASS_CONVERTER = """
import torch
import torch.nn as nn
from typing import Dict, NamedTuple
from ifed import Dataset, Float, Int, FederateConfig, Flow, Optimizer, load_params, dump_params

class AgentState(NamedTuple):
    params: Dict[str, torch.Tensor]

class Raw(Dataset):
    x = Float

class Normalized(Dataset):
    x = Float

class Normalizer:
    def __init__(self):
        self.scale = torch.load("scale.pt", weights_only=True)

    def __call__(self, source: Raw) -> Normalized:
        return Normalized(x=source.x * self.scale)

class Model(nn.Module):
    def __init__(self):
        super().__init__()
        self.fc = nn.Linear(1, 2)

    def forward(self, data: Normalized) -> torch.Tensor:
        return self.fc(data.x.unsqueeze(1))

    def loss(self, output: torch.Tensor, data: Normalized) -> torch.Tensor:
        return torch.nn.functional.cross_entropy(output, torch.zeros(output.shape[0], dtype=torch.long))

    def load(self, state: AgentState) -> None:
        load_params(self, state.params)

    def dump(self) -> AgentState:
        return AgentState(params=dump_params(self))

    @staticmethod
    def federate() -> FederateConfig:
        return FederateConfig(flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.01), local_epochs=1), batch_size=16)
""".trimIndent()

    private val MAKE_SCALE_PT = """
import torch
torch.manual_seed(7)
scale = torch.tensor(2.0)
torch.save(scale, "scale.pt")
print("scale:", scale.item())
""".trimIndent()

    private val PLAN_CONVERTER_CHAIN = """
import torch
import torch.nn as nn
from typing import Dict, NamedTuple
from ifed import Dataset, Float, Int, FederateConfig, Flow, Optimizer, load_params, dump_params

class AgentState(NamedTuple):
    params: Dict[str, torch.Tensor]

class Raw(Dataset):
    value = Float

class Cleaned(Dataset):
    value = Float

class Features(Dataset):
    feature = Float
    label = Int

def clean(source: Raw) -> Cleaned:
    return Cleaned(value=torch.relu(source.value))

def featurize(source: Cleaned) -> Features:
    return Features(feature=source.value, label=torch.zeros_like(source.value, dtype=torch.long))

class Model(nn.Module):
    def __init__(self):
        super().__init__()
        self.fc = nn.Linear(1, 2)

    def forward(self, data: Features) -> torch.Tensor:
        return self.fc(data.feature.unsqueeze(1))

    def loss(self, output: torch.Tensor, data: Features) -> torch.Tensor:
        return torch.nn.functional.cross_entropy(output, data.label.long())

    def load(self, state: AgentState) -> None:
        load_params(self, state.params)

    def dump(self) -> AgentState:
        return AgentState(params=dump_params(self))

    @staticmethod
    def federate() -> FederateConfig:
        return FederateConfig(flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.01), local_epochs=1), batch_size=16)
""".trimIndent()
  }

  private fun runPython(workDir: Path, vararg args: String): Pair<String, Int> {
    val cmd = listOf(python) + args.toList()
    val proc = ProcessBuilder(cmd)
      .directory(workDir.toFile())
      .redirectErrorStream(true)
      .start()
    val out = proc.inputStream.bufferedReader().readText()
    return out to proc.waitFor()
  }

  private fun runScript(workDir: Path, script: String): Pair<String, Int> {
    val file = workDir.resolve("_test_script.py")
    file.writeText(script)
    return runPython(workDir, file.toString())
  }

  @Test
  fun `free function converter compiles to pt and appears in config with correct metadata`(
    @TempDir planDir: Path,
    @TempDir outputDir: Path,
  ) {
    planDir.resolve("plan.py").writeText(PLAN_FREE_FUNCTION_CONVERTER)

    val result = PytorchCompiler.compile(
      venvDir = venvDir,
      planPy = planDir.resolve("plan.py"),
      outputDir = outputDir,
      exportWeights = false,
      extractConfig = true,
    )

    assertTrue(result.modelPt.toFile().exists(), "model.pt must exist")
    assertTrue(result.converterPts.containsKey("Features"), "Features converter pt must be produced")
    assertTrue(result.converterPts["Features"]!!.toFile().exists(), "Features.pt must exist on disk")

    val config = result.federateConfig!!
    val converters = config.converters
    assertNotNull(converters, "config must have converters")
    val featuresConv = converters["Features"]
    assertNotNull(featuresConv, "Features converter must be in config")
    assertEquals("converter", featuresConv.kind, "kind must be 'converter'")
    assertEquals("Iris", featuresConv.sourceDatasets.firstOrNull()?.dataset, "source_dataset must be 'Iris'")
    assertEquals(false, featuresConv.isClass, "is_class must be false for free function")
  }

  @Test
  fun `class-based converter with baked tensor weights compiles and runs correctly`(
    @TempDir planDir: Path,
    @TempDir outputDir: Path,
  ) {
    val (makeOut, makeExit) = runScript(planDir, MAKE_SCALE_PT)
    assertEquals(0, makeExit, "scale.pt creation failed:\n$makeOut")
    assertTrue(planDir.resolve("scale.pt").toFile().exists(), "scale.pt must exist")

    val scaleValue = makeOut.lines()
      .firstOrNull { it.startsWith("scale:") }
      ?.removePrefix("scale:")?.trim()?.toDouble()
    assertNotNull(scaleValue, "make script must print 'scale:' line")

    planDir.resolve("plan.py").writeText(PLAN_CLASS_CONVERTER)

    val result = PytorchCompiler.compile(
      venvDir = venvDir,
      planPy = planDir.resolve("plan.py"),
      outputDir = outputDir,
      exportWeights = false,
      extractConfig = true,
    )

    assertTrue(result.converterPts.containsKey("Normalized"), "Normalized converter pt must be produced")
    val converterPtPath = result.converterPts["Normalized"]!!.toAbsolutePath()

    val verifyScript = """
import torch
converter = torch.jit.load("$converterPtPath")
raw_batch = {"x": torch.tensor([1.0, 2.0, 3.0])}
out = converter(raw_batch)
expected_scale = $scaleValue
expected = torch.tensor([1.0, 2.0, 3.0]) * expected_scale
assert torch.allclose(out["x"], expected, atol=1e-5), f"baked scale mismatch: {out['x']} vs {expected}"
print("OK")
""".trimIndent()

    val (verifyOut, verifyExit) = runScript(outputDir, verifyScript)
    assertEquals(0, verifyExit, "converter verification failed:\n$verifyOut")
    assertTrue(verifyOut.trim().contains("OK"), "verification must print OK; got:\n$verifyOut")
  }

  @Test
  fun `converter chain compiles both intermediate and final converter pts`(
    @TempDir planDir: Path,
    @TempDir outputDir: Path,
  ) {
    planDir.resolve("plan.py").writeText(PLAN_CONVERTER_CHAIN)

    val result = PytorchCompiler.compile(
      venvDir = venvDir,
      planPy = planDir.resolve("plan.py"),
      outputDir = outputDir,
      exportWeights = false,
      extractConfig = true,
    )

    assertTrue(result.converterPts.containsKey("Cleaned"), "Cleaned converter pt must be produced")
    assertTrue(result.converterPts.containsKey("Features"), "Features converter pt must be produced")
    assertTrue(result.converterPts["Cleaned"]!!.toFile().exists(), "Cleaned.pt must exist on disk")
    assertTrue(result.converterPts["Features"]!!.toFile().exists(), "Features.pt must exist on disk")

    val config = result.federateConfig!!
    val converters = config.converters!!
    assertEquals(2, converters.size, "config must list both converters")

    val cleanedConv = converters["Cleaned"]
    assertNotNull(cleanedConv, "Cleaned converter must be in config")
    assertEquals("Raw", cleanedConv.sourceDatasets.firstOrNull()?.dataset, "Cleaned source must be Raw")

    val featuresConv = converters["Features"]
    assertNotNull(featuresConv, "Features converter must be in config")
    assertEquals("Cleaned", featuresConv.sourceDatasets.firstOrNull()?.dataset, "Features source must be Cleaned")
  }

  @Test
  fun `FederateConfigJson parse with converters key produces correct ConverterDescriptors`() {
    val json = """
      {
        "model_class": "Model",
        "flow": { "kind": "train", "local_epochs": 1, "optimizer": { "type": "sgd", "lr": 0.01 } },
        "batch_size": 16,
        "forward_params": ["Features"],
        "loss_params": ["Features"],
        "datasets": {
          "Iris": { "fields": [{ "name": "sepal_length", "dtype": "float32" }] },
          "Features": { "fields": [{ "name": "feature", "dtype": "float32" }] }
        },
        "converters": {
          "Features": { "kind": "converter", "source_datasets": [{"param": "source", "dataset": "Iris"}], "is_class": false }
        }
      }
    """.trimIndent()

    val planConfig = FederateConfigJson.parse(json).toPlanConfig()

    assertEquals(1, planConfig.converters.size, "plan config must have one converter")
    val conv = planConfig.converters["Features"]
    assertNotNull(conv, "Features converter descriptor must be present")
    assertEquals("Iris", conv.sourceDatasets.firstOrNull()?.dataset, "source dataset must be Iris")
    assertEquals(false, conv.isClass, "is_class must be false")
  }

  @Test
  fun `FederateConfigJson parse with class-based converter sets isClass true`() {
    val json = """
      {
        "model_class": "Model",
        "flow": { "kind": "train", "local_epochs": 1, "optimizer": { "type": "sgd", "lr": 0.01 } },
        "batch_size": 16,
        "forward_params": ["Normalized"],
        "loss_params": ["Normalized"],
        "datasets": {
          "Raw": { "fields": [{ "name": "x", "dtype": "float32" }] },
          "Normalized": { "fields": [{ "name": "x", "dtype": "float32" }] }
        },
        "converters": {
          "Normalized": { "kind": "converter", "source_datasets": [{"param": "source", "dataset": "Raw"}], "is_class": true }
        }
      }
    """.trimIndent()

    val planConfig = FederateConfigJson.parse(json).toPlanConfig()

    val conv = planConfig.converters["Normalized"]
    assertNotNull(conv, "Normalized converter must be present")
    assertEquals("Raw", conv.sourceDatasets.firstOrNull()?.dataset)
    assertEquals(true, conv.isClass)
  }

  @Test
  fun `FederateConfigJson with no converters key produces empty converters map in PlanConfig`() {
    val json = """
      {
        "model_class": "Model",
        "flow": { "kind": "train", "local_epochs": 1, "optimizer": { "type": "sgd", "lr": 0.01 } },
        "batch_size": 16,
        "datasets": {
          "Iris": { "fields": [{ "name": "sepal_length", "dtype": "float32" }] }
        }
      }
    """.trimIndent()

    val planConfig = FederateConfigJson.parse(json).toPlanConfig()

    assertTrue(planConfig.converters.isEmpty(), "converters must be empty when absent from JSON")
  }
}
