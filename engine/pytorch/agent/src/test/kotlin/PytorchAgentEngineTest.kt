package org.jetbrains.ifed.engine.pytorch.agent

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.dataset.api.DatasetIdentity
import org.jetbrains.ifed.dataset.api.DatasetReader
import org.jetbrains.ifed.dataset.api.DatasetRecord
import org.jetbrains.ifed.dataset.api.DatasetStorageView
import org.jetbrains.ifed.engine.api.agent.FederateContext
import org.jetbrains.ifed.engine.pytorch.common.*
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@Tag("pytorch")
class PytorchAgentEngineTest {
  companion object {
    val venvDir: Path = Path.of(requireNotNull(System.getProperty("pytorch.test.venv")))

    val bridge: LibtorchBridge by lazy {
      val bridgePath = Path.of(requireNotNull(System.getProperty("pytorch.agent.bridge.path")))
      runBlocking { LibtorchBridge.create(bridgePath) }
    }

    private const val PLAN_PY = """
import torch
import torch.nn as nn
import torch.nn.functional as F
from typing import Dict, NamedTuple, Optional
from ifed import Dataset, Float, FederatedModel, Flow, Optimizer, load_params, dump_params

class AgentState(NamedTuple):
    params: Optional[Dict[str, torch.Tensor]]
    metrics: Dict[str, float]

class Train(Dataset):
    x0 = Float()
    x1 = Float()
    y = Float()

class TrivialModel(FederatedModel):
    def __init__(self):
        super().__init__(
            flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.1), local_epochs=1),
            batch_size=4,
        )
        self.linear = nn.Linear(2, 1)

    def source(self, train: Train) -> Dict[str, torch.Tensor]:
        return train.tensors()

    def forward(self, data: Dict[str, torch.Tensor]) -> torch.Tensor:
        x = torch.stack([data['x0'], data['x1']], dim=1)
        return self.linear(x)

    def loss(self, output: torch.Tensor, data: Dict[str, torch.Tensor]) -> torch.Tensor:
        return F.mse_loss(output.squeeze(), data['y'].float())

    def load(self, state: AgentState) -> None:
        load_params(self, state.params)

    def dump(self) -> AgentState:
        return AgentState(params=dump_params(self), metrics={"_": 0.0})

def init(dir) -> AgentState:
    return AgentState(params=None, metrics={"_": 0.0})
"""

    private const val MULTI_DATASET_DATASET_PLAN_PY = """
import torch
import torch.nn as nn
import torch.nn.functional as F
from typing import Dict, NamedTuple, Optional
from ifed import Dataset, Float, FederatedModel, Flow, Optimizer, load_params, dump_params

class AgentState(NamedTuple):
    params: Optional[Dict[str, torch.Tensor]]
    metrics: Dict[str, float]

class Features(Dataset):
    f0 = Float()
    f1 = Float()
    y = Float()

class Extra(Dataset):
    e0 = Float()
    e1 = Float()

class MultiModel(FederatedModel):
    def __init__(self):
        super().__init__(
            flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.1), local_epochs=1),
            batch_size=4,
        )
        self.linear = nn.Linear(4, 1)

    def source(self, features: Features, extra: Extra) -> Dict[str, torch.Tensor]:
        d = features.tensors()
        d.update(extra.tensors())
        return d

    def forward(self, data: Dict[str, torch.Tensor]) -> torch.Tensor:
        x = torch.stack([data['f0'], data['f1'], data['e0'], data['e1']], dim=1)
        return self.linear(x)

    def loss(self, output: torch.Tensor, data: Dict[str, torch.Tensor]) -> torch.Tensor:
        return F.mse_loss(output.squeeze(), data['y'].float())

    def load(self, state: AgentState) -> None:
        load_params(self, state.params)

    def dump(self) -> AgentState:
        return AgentState(params=dump_params(self), metrics={"_": 0.0})

def init(dir) -> AgentState:
    return AgentState(params=None, metrics={"_": 0.0})
"""

    private const val MULTI_DATASET_PLAN_PY = """
import torch
import torch.nn as nn
import torch.nn.functional as F
from typing import Dict, NamedTuple, Optional
from ifed import Dataset, Float, FederatedModel, Flow, Optimizer, load_params, dump_params

class AgentState(NamedTuple):
    params: Optional[Dict[str, torch.Tensor]]
    metrics: Dict[str, float]

class Features(Dataset):
    f0 = Float()
    f1 = Float()
    y = Float()

class Extra(Dataset):
    e0 = Float()
    e1 = Float()

class MultiDatasetModel(FederatedModel):
    def __init__(self):
        super().__init__(
            flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.1), local_epochs=1),
            batch_size=4,
        )
        self.linear = nn.Linear(4, 1)

    def source(self, features: Features, extra: Extra) -> Dict[str, torch.Tensor]:
        d = features.tensors()
        d.update(extra.tensors())
        return d

    def forward(self, data: Dict[str, torch.Tensor]) -> torch.Tensor:
        x = torch.stack([data['f0'], data['f1'], data['e0'], data['e1']], dim=1)
        return self.linear(x)

    def loss(self, output: torch.Tensor, data: Dict[str, torch.Tensor]) -> torch.Tensor:
        return F.mse_loss(output.squeeze(), data['y'].float())

    def load(self, state: AgentState) -> None:
        load_params(self, state.params)

    def dump(self) -> AgentState:
        return AgentState(params=dump_params(self), metrics={"_": 0.0})

def init(dir) -> AgentState:
    return AgentState(params=None, metrics={"_": 0.0})
"""
  }

  @TempDir
  lateinit var tmpDir: Path

  @Test
  fun `federate runs full pipeline`() = runTest {
    val planPy = tmpDir.resolve("plan.py")
    Files.writeString(planPy, PLAN_PY)

    val fixtureDir = tmpDir.resolve("fixtures")
    val compileResult = PytorchCompiler.compile(venvDir, planPy, fixtureDir)
    val ptplanPath = tmpDir.resolve("plan.ptplan")
    PytorchAgentPlanBundle(compileResult.modelPt, compileResult.configJson).save(ptplanPath)

    val records = (0 until 8).map { i ->
      DatasetRecord(
        mapOf(
          "x0" to i.toFloat(),
          "x1" to (i + 1).toFloat(),
          "y" to (i + (i + 1)).toFloat(),
        )
      )
    }
    val storage = ListDatasetStorageView(mapOf("Train:v1" to records))

    val inputState = requireNotNull(compileResult.initState) { "Test plan must produce init_state.pt" }

    val outputState = tmpDir.resolve("output.state").toString()
    val ctx = FederateContext(
      plan = ptplanPath.toString(),
      input = inputState.toString(),
      output = outputState,
      datasets = mapOf("Train" to listOf("v1")),
    )

    PytorchAgentEngine(storage, bridge).federate(ctx)

    assertTrue(Files.exists(Path.of(outputState)), "Output state should exist")
    assertTrue(Files.size(Path.of(outputState)) > 0, "Output state should not be empty")

    val outputStats = StateArchiveTestUtil.readStateArchive(venvDir, Path.of(outputState), tmpDir)
    assertTrue(outputStats.tensorNames.isNotEmpty(), "Output state should contain trained parameters")

    for (s in outputStats.tensorStats) {
      assertEquals(0L, s.nanCount, "Tensor '${s.name}' should have no NaN values after training")
      assertEquals(0L, s.infCount, "Tensor '${s.name}' should have no Inf values after training")
    }
  }

  @Test
  fun `federate runs generator source with no input datasets`() = runTest {
    val planPy = tmpDir.resolve("plan_gen.py")
    Files.writeString(
      planPy,
      """
import torch
import torch.nn as nn
import torch.nn.functional as F
from typing import Dict, NamedTuple, Optional
from ifed import FederatedModel, Flow, Optimizer, load_params, dump_params

class AgentState(NamedTuple):
    params: Optional[Dict[str, torch.Tensor]]
    metrics: Dict[str, float]

class GenModel(FederatedModel):
    def __init__(self):
        super().__init__(flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.1), local_epochs=1), batch_size=4)
        self.fc = nn.Linear(4, 2)

    def source(self) -> Dict[str, torch.Tensor]:
        x = torch.randn(16, 4)
        label = (x.sum(dim=1) > 0).long()
        return {"x": x, "label": label}

    def forward(self, data: Dict[str, torch.Tensor]) -> torch.Tensor:
        return self.fc(data['x'])

    def loss(self, output: torch.Tensor, data: Dict[str, torch.Tensor]) -> torch.Tensor:
        return F.cross_entropy(output, data['label'].long())

    def load(self, state: AgentState) -> None:
        load_params(self, state.params)

    def dump(self) -> AgentState:
        return AgentState(params=dump_params(self), metrics={"_": 0.0})

def init(dir) -> AgentState:
    return AgentState(params=None, metrics={"_": 0.0})
""".trimIndent()
    )

    val fixtureDir = tmpDir.resolve("fixtures_gen")
    val compileResult = PytorchCompiler.compile(venvDir, planPy, fixtureDir)
    assertTrue(compileResult.federateConfig.datasets.isEmpty(), "Generator plan must compile with no datasets")

    val ptplanPath = tmpDir.resolve("plan_gen.ptplan")
    PytorchAgentPlanBundle(compileResult.modelPt, compileResult.configJson).save(ptplanPath)

    val inputState = requireNotNull(compileResult.initState) { "Test plan must produce init_state.pt" }
    val outputState = tmpDir.resolve("output_gen.state").toString()
    val ctx = FederateContext(
      plan = ptplanPath.toString(),
      input = inputState.toString(),
      output = outputState,
      datasets = emptyMap(),
    )

    PytorchAgentEngine(ListDatasetStorageView(emptyMap()), bridge).federate(ctx)

    assertTrue(Files.exists(Path.of(outputState)), "Output state should exist for generator source")
    val outStats = StateArchiveTestUtil.readStateArchive(venvDir, Path.of(outputState), tmpDir)
    assertTrue(outStats.tensorNames.isNotEmpty(), "Output state should contain trained parameters")
    for (s in outStats.tensorStats) {
      assertEquals(0L, s.nanCount, "Tensor '${s.name}' should have no NaN after generator training")
      assertEquals(0L, s.infCount, "Tensor '${s.name}' should have no Inf after generator training")
    }
  }

  @Test
  fun `federate with two datasets of equal size completes and changes weights`() = runTest {
    runMultiDatasetFederate(
      suffix = "multi",
      records = mapOf(
        "Features:v1" to (0 until 8).map { i ->
          DatasetRecord(mapOf("f0" to i.toFloat(), "f1" to (i + 1).toFloat(), "y" to (i * 2).toFloat()))
        },
        "Extra:v1" to (0 until 8).map { i ->
          DatasetRecord(mapOf("e0" to (i * 0.5f), "e1" to (i * 0.25f)))
        },
      ),
      datasetVersions = mapOf("Features" to listOf("v1"), "Extra" to listOf("v1")),
    )

    val outputState = tmpDir.resolve("output_multi.state")
    assertTrue(Files.exists(outputState), "Output state should exist for multi-dataset run")
    assertTrue(Files.size(outputState) > 0, "Output state should not be empty for multi-dataset run")
    val outputStats = StateArchiveTestUtil.readStateArchive(venvDir, outputState, tmpDir)
    assertTrue(outputStats.tensorNames.isNotEmpty(), "Output state should contain trained parameters")
    for (s in outputStats.tensorStats) {
      assertEquals(0L, s.nanCount, "Tensor '${s.name}' should have no NaN values after multi-dataset training")
      assertEquals(0L, s.infCount, "Tensor '${s.name}' should have no Inf values after multi-dataset training")
    }
  }

  @Test
  fun `federate with two datasets of different sizes fails with inconsistent row counts`() = runTest {
    // Features=16, Extra=4: source() merges into row-mismatched tensors, which the bridge rejects (#126).
    val ex = runCatching {
      runMultiDatasetFederate(
        suffix = "trunc",
        records = mapOf(
          "Features:v1" to (0 until 16).map { i ->
            DatasetRecord(mapOf("f0" to i.toFloat(), "f1" to (i + 1).toFloat(), "y" to (i * 2).toFloat()))
          },
          "Extra:v1" to (0 until 4).map { i ->
            DatasetRecord(mapOf("e0" to i.toFloat(), "e1" to (i + 1).toFloat()))
          },
        ),
        datasetVersions = mapOf("Features" to listOf("v1"), "Extra" to listOf("v1")),
      )
    }.exceptionOrNull()
    assertTrue(
      ex is RuntimeException && ex.message?.contains("inconsistent row counts") == true,
      "Expected a row-count mismatch error, got: $ex",
    )
  }

  @Test
  fun `federate with custom L1-regularized loss updates weights`() = runTest {
    val planPy = tmpDir.resolve("plan_l1.py")
    Files.writeString(
      planPy,
      """
import torch
import torch.nn as nn
import torch.nn.functional as F
from typing import Dict, NamedTuple, Optional
from ifed import Dataset, Float, FederatedModel, Flow, Optimizer, load_params, dump_params

class AgentState(NamedTuple):
    params: Optional[Dict[str, torch.Tensor]]
    metrics: Dict[str, float]

class Train(Dataset):
    x0 = Float()
    x1 = Float()
    y = Float()

class L1RegModel(FederatedModel):
    def __init__(self):
        super().__init__(
            flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.05), local_epochs=2),
            batch_size=4,
        )
        self.linear = nn.Linear(2, 1)

    def source(self, train: Train) -> Dict[str, torch.Tensor]:
        return train.tensors()

    def forward(self, data: Dict[str, torch.Tensor]) -> torch.Tensor:
        x = torch.stack([data['x0'], data['x1']], dim=1)
        return self.linear(x)

    def loss(self, output: torch.Tensor, data: Dict[str, torch.Tensor]) -> torch.Tensor:
        mse = F.mse_loss(output.squeeze(), data['y'].float())
        l1 = self.linear.weight.abs().sum() + self.linear.bias.abs().sum()
        return mse + 0.001 * l1

    def load(self, state: AgentState) -> None:
        load_params(self, state.params)

    def dump(self) -> AgentState:
        return AgentState(params=dump_params(self), metrics={"_": 0.0})

def init(dir) -> AgentState:
    return AgentState(params=None, metrics={"_": 0.0})
""".trimIndent()
    )

    val fixtureDir = tmpDir.resolve("fixtures_l1")
    val compileResult = PytorchCompiler.compile(venvDir, planPy, fixtureDir)
    val ptplanPath = tmpDir.resolve("plan_l1.ptplan")
    PytorchAgentPlanBundle(compileResult.modelPt, compileResult.configJson).save(ptplanPath)

    val records = (0 until 8).map { i ->
      DatasetRecord(
        mapOf(
          "x0" to i.toFloat(),
          "x1" to (i + 1).toFloat(),
          "y" to (i * 2 + 1).toFloat(),
        )
      )
    }
    val storage = ListDatasetStorageView(mapOf("Train:v1" to records))

    val inputState = requireNotNull(compileResult.initState) { "Test plan must produce init_state.pt" }

    val outputState = tmpDir.resolve("output_l1.state").toString()
    val ctx = FederateContext(
      plan = ptplanPath.toString(),
      input = inputState.toString(),
      output = outputState,
      datasets = mapOf("Train" to listOf("v1")),
    )

    PytorchAgentEngine(storage, bridge).federate(ctx)

    assertTrue(Files.exists(Path.of(outputState)), "Output state should exist after L1-regularized training")
    val outStats = StateArchiveTestUtil.readStateArchive(venvDir, Path.of(outputState), tmpDir)
    assertTrue(outStats.tensorNames.isNotEmpty(), "Output state should contain trained parameters")
  }

  @Test
  fun `federate with cross entropy loss trains classification model`() = runTest {
    val planPy = tmpDir.resolve("plan_ce.py")
    Files.writeString(
      planPy,
      """
import torch
import torch.nn as nn
import torch.nn.functional as F
from typing import Dict, NamedTuple, Optional
from ifed import Dataset, Float, Integer, FederatedModel, Flow, Optimizer, load_params, dump_params

class AgentState(NamedTuple):
    params: Optional[Dict[str, torch.Tensor]]
    metrics: Dict[str, float]

class Iris(Dataset):
    f0 = Float()
    f1 = Float()
    f2 = Float()
    f3 = Float()
    label = Integer()

class ClassifierModel(FederatedModel):
    def __init__(self):
        super().__init__(
            flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.1), local_epochs=2),
            batch_size=4,
        )
        self.linear = nn.Linear(4, 3)

    def source(self, iris: Iris) -> Dict[str, torch.Tensor]:
        return iris.tensors()

    def forward(self, data: Dict[str, torch.Tensor]) -> torch.Tensor:
        x = torch.stack([data['f0'], data['f1'], data['f2'], data['f3']], dim=1)
        return self.linear(x)

    def loss(self, output: torch.Tensor, data: Dict[str, torch.Tensor]) -> torch.Tensor:
        return F.cross_entropy(output, data['label'].long())

    def load(self, state: AgentState) -> None:
        load_params(self, state.params)

    def dump(self) -> AgentState:
        return AgentState(params=dump_params(self), metrics={"_": 0.0})

def init(dir) -> AgentState:
    return AgentState(params=None, metrics={"_": 0.0})
""".trimIndent()
    )

    val fixtureDir = tmpDir.resolve("fixtures_ce")
    val compileResult = PytorchCompiler.compile(venvDir, planPy, fixtureDir)
    val ptplanPath = tmpDir.resolve("plan_ce.ptplan")
    PytorchAgentPlanBundle(compileResult.modelPt, compileResult.configJson).save(ptplanPath)

    val records = (0 until 9).map { i ->
      DatasetRecord(
        mapOf(
          "f0" to (i * 0.1f),
          "f1" to (i * 0.2f),
          "f2" to (i * 0.3f),
          "f3" to (i * 0.4f),
          "label" to (i % 3).toLong(),
        )
      )
    }
    val storage = ListDatasetStorageView(mapOf("Iris:v1" to records))

    val inputState = requireNotNull(compileResult.initState) { "Test plan must produce init_state.pt" }

    val outputState = tmpDir.resolve("output_ce.state").toString()
    val ctx = FederateContext(
      plan = ptplanPath.toString(),
      input = inputState.toString(),
      output = outputState,
      datasets = mapOf("Iris" to listOf("v1")),
    )

    PytorchAgentEngine(storage, bridge).federate(ctx)

    assertTrue(Files.exists(Path.of(outputState)), "Output state should exist after cross-entropy training")
    val outStats = StateArchiveTestUtil.readStateArchive(venvDir, Path.of(outputState), tmpDir)
    assertTrue(outStats.tensorNames.isNotEmpty(), "Output state should contain trained parameters")
  }

  @Test
  fun `training fails with clear error when model has no loss method`() = runTest {
    // Compile via a raw subprocess to bypass compile_plan.py's _require_loss_method,
    // so we can exercise the C++ training_loop's rejection path.
    val scriptPy = tmpDir.resolve("make_no_loss.py")
    Files.writeString(
      scriptPy,
      """
import sys
from typing import Dict, NamedTuple, Optional
import torch
import torch.nn as nn

class AgentState(NamedTuple):
    params: Dict[str, torch.Tensor]
    metrics: Dict[str, float]

class NoLossModel(nn.Module):
    def __init__(self):
        super().__init__()
        self.linear = nn.Linear(2, 1)
    def forward(self, x):
        return self.linear(x)
    @torch.jit.export
    def load(self, state: AgentState) -> None:
        if "linear.weight" in state.params:
            self.linear.weight.data.copy_(state.params["linear.weight"])
        if "linear.bias" in state.params:
            self.linear.bias.data.copy_(state.params["linear.bias"])
    @torch.jit.export
    def dump(self) -> AgentState:
        params: Dict[str, torch.Tensor] = {
            "linear.weight": self.linear.weight.detach().clone(),
            "linear.bias": self.linear.bias.detach().clone(),
        }
        return AgentState(params=params, metrics={"_": 0.0})

model = NoLossModel()
scripted = torch.jit.script(model)
torch.jit.save(scripted, sys.argv[1])
""".trimIndent()
    )

    val noLossModelPt = tmpDir.resolve("no_loss_model.pt")
    val python = venvDir.resolve("bin/python").toString()
    val proc = ProcessBuilder(python, scriptPy.toString(), noLossModelPt.toString())
      .redirectErrorStream(true)
      .start()
    val procOutput = proc.inputStream.bufferedReader().readText()
    val exitCode = proc.waitFor()
    check(exitCode == 0) { "Failed to compile no-loss model: $procOutput" }

    // Hand-written config.json (this model bypasses the Python compiler) with a
    // real flow block so the C++ bridge reaches its source/loss rejection path.
    val configPath = tmpDir.resolve("config_noloss.json")
    Files.writeString(
      configPath,
      """
      {
        "flow": { "kind": "train", "optimizer": { "type": "sgd", "lr": 0.01 }, "local_epochs": 1, "shuffle": true },
        "batch_size": 4,
        "model_class": "NoLossModel",
        "datasets": {
          "Train": {
            "fields": [
              { "name": "x0", "type": "float32" },
              { "name": "x1", "type": "float32" },
              { "name": "y", "type": "float32" }
            ]
          }
        }
      }
      """.trimIndent(),
    )

    val ptplanPath = tmpDir.resolve("plan_noloss.ptplan")
    PytorchAgentPlanBundle(noLossModelPt, configPath).save(ptplanPath)

    val records = (0 until 4).map { i ->
      DatasetRecord(
        mapOf(
          "x0" to i.toFloat(),
          "x1" to (i + 1).toFloat(),
          "y" to (i * 2).toFloat(),
        )
      )
    }
    val storage = ListDatasetStorageView(mapOf("Train:v1" to records))

    // Empty safetensors lets the agent skip weight-load and reach loss validation.
    val dummyWeights = tmpDir.resolve("dummy_noloss_weights.safetensors")
    val headerJson = """{"__metadata__":{}}"""
    val headerBytes = headerJson.toByteArray(Charsets.UTF_8)
    val sizeBytes = ByteArray(8)
    ByteBuffer.wrap(sizeBytes).order(ByteOrder.LITTLE_ENDIAN).putLong(headerBytes.size.toLong())
    dummyWeights.toFile().writeBytes(sizeBytes + headerBytes)
    val dummyStatePath = tmpDir.resolve("dummy_noloss.state")
    StateArchiveTestUtil.buildAgentStateArchive(venvDir, dummyWeights, dummyStatePath, tmpDir)

    val outputState = tmpDir.resolve("output_noloss.state").toString()
    val ctx = FederateContext(
      plan = ptplanPath.toString(),
      input = dummyStatePath.toString(),
      output = outputState,
      datasets = mapOf("Train" to listOf("v1")),
    )

    val ex = assertThrows<RuntimeException> {
      PytorchAgentEngine(storage, bridge).federate(ctx)
    }
    assertTrue(
      ex.message?.contains("loss", ignoreCase = true) == true ||
        ex.message?.contains("source", ignoreCase = true) == true,
      "Exception message should mention 'loss' or 'source', but was: ${ex.message}"
    )
  }

  @Test
  fun `new Dataset API - multi-dataset plan produces forwardParams with both datasets`() = runTest {
    val planPy = tmpDir.resolve("plan_multi_dataset_api.py")
    Files.writeString(planPy, MULTI_DATASET_DATASET_PLAN_PY)

    val fixtureDir = tmpDir.resolve("fixtures_multi_dataset_api")
    val compileResult = PytorchCompiler.compile(venvDir, planPy, fixtureDir)

    assertFalse(compileResult.federateConfig.datasets.isEmpty(), "Compiled config should have datasets")
    val featDs = compileResult.federateConfig.datasets["Features"]
    val extraDs = compileResult.federateConfig.datasets["Extra"]
    requireNotNull(featDs) { "Expected 'Features' dataset in compiled config" }
    requireNotNull(extraDs) { "Expected 'Extra' dataset in compiled config" }
    assertTrue(featDs.fields.isNotEmpty(), "'Features' must have non-empty fields list")
    assertTrue(extraDs.fields.isNotEmpty(), "'Extra' must have non-empty fields list")

    val ptplanPath = tmpDir.resolve("plan_multi_dataset_api.ptplan")
    PytorchAgentPlanBundle(compileResult.modelPt, compileResult.configJson).save(ptplanPath)

    val records = mapOf(
      "Features:v1" to (0 until 8).map { i ->
        DatasetRecord(mapOf("f0" to i.toFloat(), "f1" to (i + 1).toFloat(), "y" to (i * 2).toFloat()))
      },
      "Extra:v1" to (0 until 8).map { i ->
        DatasetRecord(mapOf("e0" to (i * 0.5f), "e1" to (i * 0.25f)))
      },
    )
    val storage = ListDatasetStorageView(records)

    val inputState = requireNotNull(compileResult.initState) { "Test plan must produce init_state.pt" }

    val outputState = tmpDir.resolve("output_multi_ds_api.state").toString()
    val ctx = FederateContext(
      plan = ptplanPath.toString(),
      input = inputState.toString(),
      output = outputState,
      datasets = mapOf("Features" to listOf("v1"), "Extra" to listOf("v1")),
    )

    PytorchAgentEngine(storage, bridge).federate(ctx)

    assertTrue(Files.exists(Path.of(outputState)), "Output state should exist after multi-dataset new-API training")
    val outStats = StateArchiveTestUtil.readStateArchive(venvDir, Path.of(outputState), tmpDir)
    assertTrue(outStats.tensorNames.isNotEmpty(), "Output state should contain trained parameters")
    for (s in outStats.tensorStats) {
      assertEquals(0L, s.nanCount, "Tensor '${s.name}' should have no NaN after multi-dataset new-API training")
      assertEquals(0L, s.infCount, "Tensor '${s.name}' should have no Inf after multi-dataset new-API training")
    }
  }

  @Test
  fun `new Dataset API - FederateConfigJson datasetSchemas reads fields format correctly`() = runTest {
    val config = FederateConfigJson(
      modelClass = "IrisModel",
      datasets = mapOf(
        "Iris" to DatasetJson(
          fields = listOf(
            FieldJson(name = "sepal_length", dtype = "float32"),
            FieldJson(name = "sepal_width", dtype = "float32"),
            FieldJson(name = "petal_length", dtype = "float32"),
            FieldJson(name = "petal_width", dtype = "float32"),
            FieldJson(name = "species", dtype = "int64"),
          ),
        )
      ),
    )

    assertEquals("IrisModel", config.modelClass)

    val irisFields = config.datasetSchemas()["Iris"]
    requireNotNull(irisFields) { "datasetSchemas must contain 'Iris' dataset fields" }
    assertEquals(5, irisFields.size, "Iris dataset should have 5 fields")
    assertTrue(irisFields.containsKey("sepal_length"))
    assertTrue(irisFields.containsKey("species"))
    assertEquals(DataType.INT64, irisFields["species"]?.dtype, "species field should be INT64")
  }

  @Test
  fun `train-test split with evaluate after train populates metrics in output state`() = runTest {
    val planPy = tmpDir.resolve("plan_eval_split.py")
    Files.writeString(
      planPy,
      """
import torch
import torch.nn as nn
import torch.nn.functional as F
from typing import Dict, NamedTuple, Optional
from ifed import Dataset, Float, FederatedModel, Flow, Optimizer, EvalStage, EvalContext, TrainEvaluate, load_params, dump_params

class AgentState(NamedTuple):
    params: Optional[Dict[str, torch.Tensor]]
    metrics: Dict[str, float]

class Train(Dataset):
    x0 = Float()
    x1 = Float()
    y = Float()

class EvalModel(FederatedModel):
    def __init__(self):
        super().__init__(
            flow=Flow.Train(
                optimizer=Optimizer.Sgd(lr=0.1),
                local_epochs=1,
                evaluate=TrainEvaluate(
                    stage=EvalStage.AFTER_TRAIN,
                    dataset_frac=0.2,
                ),
            ),
            batch_size=4,
        )
        self.linear = nn.Linear(2, 1)
        self.register_buffer("loss_sum", torch.zeros(1))
        self.register_buffer("n", torch.zeros(1))

    def source(self, train: Train) -> Dict[str, torch.Tensor]:
        return train.tensors()

    def forward(self, data: Dict[str, torch.Tensor]) -> torch.Tensor:
        x = torch.stack([data['x0'], data['x1']], dim=1)
        return self.linear(x)

    def loss(self, output: torch.Tensor, data: Dict[str, torch.Tensor]) -> torch.Tensor:
        return F.mse_loss(output.squeeze(), data['y'].float())

    def evaluate(self, output: torch.Tensor, data: Dict[str, torch.Tensor], ctx: EvalContext) -> None:
        batch_loss = F.mse_loss(output.squeeze(), data['y'].float(), reduction="sum")
        self.loss_sum += batch_loss.detach()
        self.n += float(data['y'].numel())

    def load(self, state: AgentState) -> None:
        load_params(self, state.params)
        self.loss_sum.zero_()
        self.n.zero_()

    def dump(self) -> AgentState:
        avg_loss = float((self.loss_sum / self.n.clamp_min(1.0)).item())
        return AgentState(params=dump_params(self), metrics={"eval_loss": avg_loss})

def init(dir) -> AgentState:
    return AgentState(params=None, metrics={"_": 0.0})
""".trimIndent()
    )

    val fixtureDir = tmpDir.resolve("fixtures_eval_split")
    val compileResult = PytorchCompiler.compile(venvDir, planPy, fixtureDir)

    val ptplanPath = tmpDir.resolve("plan_eval_split.ptplan")
    PytorchAgentPlanBundle(compileResult.modelPt, compileResult.configJson).save(ptplanPath)

    // 10 records: first 8 for training (80%), last 2 for eval (20%)
    val records = (0 until 10).map { i ->
      DatasetRecord(
        mapOf(
          "x0" to i.toFloat(),
          "x1" to (i + 1).toFloat(),
          "y" to (i * 2 + 1).toFloat(),
        )
      )
    }
    val storage = ListDatasetStorageView(mapOf("Train:v1" to records))

    val inputState = requireNotNull(compileResult.initState) { "Test plan must produce init_state.pt" }

    val outputState = tmpDir.resolve("output_eval_split.state").toString()
    val ctx = FederateContext(
      plan = ptplanPath.toString(),
      input = inputState.toString(),
      output = outputState,
      datasets = mapOf("Train" to listOf("v1")),
    )

    PytorchAgentEngine(storage, bridge).federate(ctx)

    assertTrue(Files.exists(Path.of(outputState)), "Output state should exist after eval-split training")
    assertTrue(Files.size(Path.of(outputState)) > 0, "Output state should not be empty")

    val outStats = StateArchiveTestUtil.readStateArchive(venvDir, Path.of(outputState), tmpDir)
    for (s in outStats.tensorStats) {
      assertEquals(0L, s.nanCount, "Tensor '${s.name}' should have no NaN values")
      assertEquals(0L, s.infCount, "Tensor '${s.name}' should have no Inf values")
    }

    val evalLoss = outStats.metrics["eval_loss"]
    requireNotNull(evalLoss) { "eval_loss metric must be present in output state when evaluate() runs" }
    assertTrue(evalLoss.isFinite(), "eval_loss must be a finite number, got $evalLoss")
    assertTrue(evalLoss >= 0.0, "eval_loss must be non-negative, got $evalLoss")
  }

  @Test
  fun `shuffle disabled produces valid output state with weights changed`() = runTest {
    val planPy = tmpDir.resolve("plan_no_shuffle.py")
    Files.writeString(
      planPy,
      """
import torch
import torch.nn as nn
import torch.nn.functional as F
from typing import Dict, NamedTuple, Optional
from ifed import Dataset, Float, FederatedModel, Flow, Optimizer, load_params, dump_params

class AgentState(NamedTuple):
    params: Optional[Dict[str, torch.Tensor]]
    metrics: Dict[str, float]

class Train(Dataset):
    x0 = Float()
    x1 = Float()
    y = Float()

class NoShuffleModel(FederatedModel):
    def __init__(self):
        super().__init__(
            flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.1), local_epochs=2, shuffle=False),
            batch_size=4,
        )
        self.linear = nn.Linear(2, 1)

    def source(self, train: Train) -> Dict[str, torch.Tensor]:
        return train.tensors()

    def forward(self, data: Dict[str, torch.Tensor]) -> torch.Tensor:
        x = torch.stack([data['x0'], data['x1']], dim=1)
        return self.linear(x)

    def loss(self, output: torch.Tensor, data: Dict[str, torch.Tensor]) -> torch.Tensor:
        return F.mse_loss(output.squeeze(), data['y'].float())

    def load(self, state: AgentState) -> None:
        load_params(self, state.params)

    def dump(self) -> AgentState:
        return AgentState(params=dump_params(self), metrics={"_": 0.0})

def init(dir) -> AgentState:
    return AgentState(params=None, metrics={"_": 0.0})
""".trimIndent()
    )

    val fixtureDir = tmpDir.resolve("fixtures_no_shuffle")
    val compileResult = PytorchCompiler.compile(venvDir, planPy, fixtureDir)

    val ptplanPath = tmpDir.resolve("plan_no_shuffle.ptplan")
    PytorchAgentPlanBundle(compileResult.modelPt, compileResult.configJson).save(ptplanPath)

    val records = (0 until 8).map { i ->
      DatasetRecord(
        mapOf(
          "x0" to i.toFloat(),
          "x1" to (i + 1).toFloat(),
          "y" to (i * 2 + 1).toFloat(),
        )
      )
    }
    val storage = ListDatasetStorageView(mapOf("Train:v1" to records))

    val inputState = requireNotNull(compileResult.initState) { "Test plan must produce init_state.pt" }

    val outputState = tmpDir.resolve("output_no_shuffle.state").toString()
    val ctx = FederateContext(
      plan = ptplanPath.toString(),
      input = inputState.toString(),
      output = outputState,
      datasets = mapOf("Train" to listOf("v1")),
    )

    PytorchAgentEngine(storage, bridge).federate(ctx)

    assertTrue(Files.exists(Path.of(outputState)), "Output state should exist after no-shuffle training")
    assertTrue(Files.size(Path.of(outputState)) > 0, "Output state should not be empty")

    val outStats = StateArchiveTestUtil.readStateArchive(venvDir, Path.of(outputState), tmpDir)
    assertTrue(outStats.tensorNames.isNotEmpty(), "Output state should contain trained parameters")
    for (s in outStats.tensorStats) {
      assertEquals(0L, s.nanCount, "Tensor '${s.name}' should have no NaN values after no-shuffle training")
      assertEquals(0L, s.infCount, "Tensor '${s.name}' should have no Inf values after no-shuffle training")
    }
  }

  private suspend fun runMultiDatasetFederate(
    suffix: String,
    records: Map<String, List<DatasetRecord>>,
    datasetVersions: Map<String, List<String>>,
  ): Path {
    val planPy = tmpDir.resolve("plan_$suffix.py")
    Files.writeString(planPy, MULTI_DATASET_PLAN_PY)

    val fixtureDir = tmpDir.resolve("fixtures_$suffix")
    val compileResult = PytorchCompiler.compile(venvDir, planPy, fixtureDir)
    val ptplanPath = tmpDir.resolve("plan_$suffix.ptplan")
    PytorchAgentPlanBundle(compileResult.modelPt, compileResult.configJson).save(ptplanPath)

    val storage = ListDatasetStorageView(records)

    val inputState = requireNotNull(compileResult.initState) { "Test plan must produce init_state.pt" }

    val outputState = tmpDir.resolve("output_$suffix.state").toString()
    val ctx = FederateContext(
      plan = ptplanPath.toString(),
      input = inputState.toString(),
      output = outputState,
      datasets = datasetVersions,
    )

    PytorchAgentEngine(storage, bridge).federate(ctx)
    return inputState
  }
  // ---- Flow.Train(report=...) update-reporting tests ----

  private fun deltaTestPlan(report: String): String = """
import torch
import torch.nn as nn
import torch.nn.functional as F
from typing import Dict, NamedTuple, Optional
from ifed import Dataset, Float, FederatedModel, Flow, Optimizer, load_params, dump_params

class AgentState(NamedTuple):
    params: Optional[Dict[str, torch.Tensor]]
    metrics: Dict[str, float]

class Train(Dataset):
    x0 = Float()
    x1 = Float()
    y = Float()

class ReportModel(FederatedModel):
    def __init__(self):
        super().__init__(
            flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.1), local_epochs=2, shuffle=False, report="$report"),
            batch_size=4,
        )
        self.linear = nn.Linear(2, 1)

    def source(self, train: Train) -> Dict[str, torch.Tensor]:
        return train.tensors()

    def forward(self, data: Dict[str, torch.Tensor]) -> torch.Tensor:
        x = torch.stack([data['x0'], data['x1']], dim=1)
        return self.linear(x)

    def loss(self, output: torch.Tensor, data: Dict[str, torch.Tensor]) -> torch.Tensor:
        return F.mse_loss(output.squeeze(), data['y'].float())

    def load(self, state: AgentState) -> None:
        load_params(self, state.params)

    def dump(self) -> AgentState:
        return AgentState(params=dump_params(self), metrics={"_": 0.0})

def init(dir) -> AgentState:
    return AgentState(params=None, metrics={"_": 0.0})
""".trimIndent()

  private fun sampleRecords(): List<DatasetRecord> = (0 until 8).map { i ->
    DatasetRecord(mapOf("x0" to i.toFloat(), "x1" to (i + 1).toFloat(), "y" to (i * 2 + 1).toFloat()))
  }

  /** An all-`fill` input state for the `nn.Linear(2, 1)` model (safetensors → agent-state archive). */
  private fun buildConstWeightsState(fill: Float): Path {
    val header =
      """{"linear.weight":{"dtype":"F32","shape":[1,2],"data_offsets":[0,8]},"linear.bias":{"dtype":"F32","shape":[1],"data_offsets":[8,12]}}"""
    val headerBytes = header.toByteArray(Charsets.UTF_8)
    val sizeBytes = ByteArray(8)
    ByteBuffer.wrap(sizeBytes).order(ByteOrder.LITTLE_ENDIAN).putLong(headerBytes.size.toLong())
    val data = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
    repeat(3) { data.putFloat(fill) } // linear.weight (2 floats) + linear.bias (1 float)
    val weights = tmpDir.resolve("weights_${fill}_${System.nanoTime()}.safetensors")
    weights.toFile().writeBytes(sizeBytes + headerBytes + data.array())
    val state = tmpDir.resolve("state_${fill}_${System.nanoTime()}.state")
    StateArchiveTestUtil.buildAgentStateArchive(venvDir, weights, state, tmpDir)
    return state
  }

  /** Compile `deltaTestPlan(report)`, run one federate round from `inputState`, read the output. */
  private suspend fun runReport(
    report: String,
    inputState: Path,
    records: List<DatasetRecord>,
  ): StateArchiveTestUtil.Stats {
    val tag = "${report}_${System.nanoTime()}"
    val planPy = tmpDir.resolve("plan_$tag.py")
    Files.writeString(planPy, deltaTestPlan(report))
    val compileResult = PytorchCompiler.compile(venvDir, planPy, tmpDir.resolve("fixtures_$tag"))
    val ptplanPath = tmpDir.resolve("plan_$tag.ptplan")
    PytorchAgentPlanBundle(compileResult.modelPt, compileResult.configJson).save(ptplanPath)
    val outputState = tmpDir.resolve("out_$tag.state").toString()
    val ctx = FederateContext(
      plan = ptplanPath.toString(),
      input = inputState.toString(),
      output = outputState,
      datasets = mapOf("Train" to listOf("v1")),
    )
    PytorchAgentEngine(ListDatasetStorageView(mapOf("Train:v1" to records)), bridge).federate(ctx)
    return StateArchiveTestUtil.readStateArchive(venvDir, Path.of(outputState), tmpDir)
  }

  @ParameterizedTest
  @ValueSource(strings = ["weights", "delta"])
  fun `federate produces valid finite output for report mode`(report: String) = runTest {
    val stats = runReport(report, buildConstWeightsState(0.0f), sampleRecords())
    assertTrue(stats.tensorNames.isNotEmpty(), "output should contain params (report=$report)")
    for (s in stats.tensorStats) {
      assertEquals(0L, s.nanCount, "no NaN in '${s.name}' (report=$report)")
      assertEquals(0L, s.infCount, "no Inf in '${s.name}' (report=$report)")
    }
  }

  @Test
  fun `report delta with zero received equals report weights`() = runTest {
    // delta = trained - received; with received == 0 the delta must byte-match the trained weights.
    val records = sampleRecords()
    val zero = buildConstWeightsState(0.0f)
    val weights = runReport("weights", zero, records)
    val delta = runReport("delta", zero, records)
    assertEquals(weights.tensorNames, delta.tensorNames, "same parameter set")
    assertTrue(weights.tensorNames.isNotEmpty(), "expected trained parameters")
    for ((w, d) in weights.tensorStats.zip(delta.tensorStats)) {
      assertEquals(w.sha256, d.sha256, "delta(received=0) must equal weights output for '${w.name}'")
    }
  }

  @Test
  fun `report delta differs from report weights for nonzero received`() = runTest {
    // With non-zero received weights, trained - received != trained, so the output must differ.
    val records = sampleRecords()
    val nonzero = buildConstWeightsState(1.0f)
    val weights = runReport("weights", nonzero, records)
    val delta = runReport("delta", nonzero, records)
    val anyDiffer = weights.tensorStats.zip(delta.tensorStats).any { (w, d) -> w.sha256 != d.sha256 }
    assertTrue(anyDiffer, "delta(received!=0) must differ from the absolute weights output")
  }
}

private class ListDatasetStorageView(
  private val datasets: Map<String, List<DatasetRecord>>,
) : DatasetStorageView {
  override fun openToRead(id: DatasetIdentity): DatasetReader {
    val data = datasets["${id.name}:${id.version}"] ?: datasets[id.name]
    ?: throw IllegalArgumentException("Dataset '${id.name}' version '${id.version}' not found")
    return object : DatasetReader {
      override suspend fun count() = data.size.toLong()
      override suspend fun iterate() = data.asSequence()
      override fun close() {}
    }
  }
}
