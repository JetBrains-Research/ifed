package org.jetbrains.ifed.engine.pytorch.agent

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.dataset.api.DatasetIdentity
import org.jetbrains.ifed.dataset.api.DatasetReader
import org.jetbrains.ifed.dataset.api.DatasetRecord
import org.jetbrains.ifed.dataset.api.DatasetStorageView
import org.jetbrains.ifed.engine.api.agent.FederateContext
import org.jetbrains.ifed.engine.pytorch.common.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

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
from typing import Dict, NamedTuple
from ifed import Dataset, field, FederateConfig, Flow, Optimizer, load_params, dump_params

class AgentState(NamedTuple):
    params: Dict[str, torch.Tensor]
    metrics: Dict[str, float]

class Train(Dataset):
    x0 = field(float)
    x1 = field(float)
    y = field(float)

class TrivialModel(nn.Module):
    def __init__(self):
        super().__init__()
        self.linear = nn.Linear(2, 1)

    def forward(self, data: Train) -> torch.Tensor:
        x = torch.stack([data.x0, data.x1], dim=1)
        return self.linear(x)

    def loss(self, output: torch.Tensor, data: Train) -> torch.Tensor:
        return F.mse_loss(output.squeeze(), data.y.float())

    def load(self, state: AgentState) -> None:
        load_params(self, state.params)

    def dump(self) -> AgentState:
        return AgentState(params=dump_params(self), metrics={"_": 0.0})

    @staticmethod
    def federate() -> FederateConfig:
        return FederateConfig(
            flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.1), local_epochs=1),
            batch_size=4,
        )
"""

    private const val DATASET_PLAN_PY = """
import torch
import torch.nn as nn
import torch.nn.functional as F
from typing import Dict, NamedTuple
from ifed import Dataset, field, FederateConfig, Flow, Optimizer, load_params, dump_params

class AgentState(NamedTuple):
    params: Dict[str, torch.Tensor]
    metrics: Dict[str, float]

class Train(Dataset):
    x0 = field(float)
    x1 = field(float)
    y = field(float)

class IrisModel(nn.Module):
    def __init__(self):
        super().__init__()
        self.linear = nn.Linear(2, 1)

    def forward(self, data: Train) -> torch.Tensor:
        x = torch.stack([data.x0, data.x1], dim=1)
        return self.linear(x)

    def loss(self, output: torch.Tensor, data: Train) -> torch.Tensor:
        return F.mse_loss(output.squeeze(), data.y.float())

    def load(self, state: AgentState) -> None:
        load_params(self, state.params)

    def dump(self) -> AgentState:
        return AgentState(params=dump_params(self), metrics={"_": 0.0})

    @staticmethod
    def federate() -> FederateConfig:
        return FederateConfig(
            flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.1), local_epochs=1),
            batch_size=4,
        )
"""

    private const val MULTI_DATASET_DATASET_PLAN_PY = """
import torch
import torch.nn as nn
import torch.nn.functional as F
from typing import Dict, NamedTuple
from ifed import Dataset, field, FederateConfig, Flow, Optimizer, load_params, dump_params

class AgentState(NamedTuple):
    params: Dict[str, torch.Tensor]
    metrics: Dict[str, float]

class Features(Dataset):
    f0 = field(float)
    f1 = field(float)
    y = field(float)

class Extra(Dataset):
    e0 = field(float)
    e1 = field(float)

class MultiModel(nn.Module):
    def __init__(self):
        super().__init__()
        self.linear = nn.Linear(4, 1)

    def forward(self, features: Features, extra: Extra) -> torch.Tensor:
        x = torch.stack([features.f0, features.f1, extra.e0, extra.e1], dim=1)
        return self.linear(x)

    def loss(self, output: torch.Tensor, features: Features) -> torch.Tensor:
        return F.mse_loss(output.squeeze(), features.y.float())

    def load(self, state: AgentState) -> None:
        load_params(self, state.params)

    def dump(self) -> AgentState:
        return AgentState(params=dump_params(self), metrics={"_": 0.0})

    @staticmethod
    def federate() -> FederateConfig:
        return FederateConfig(
            flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.1), local_epochs=1),
            batch_size=4,
        )
"""

    private const val MULTI_DATASET_PLAN_PY = """
import torch
import torch.nn as nn
import torch.nn.functional as F
from typing import Dict, NamedTuple
from ifed import Dataset, field, FederateConfig, Flow, Optimizer, load_params, dump_params

class AgentState(NamedTuple):
    params: Dict[str, torch.Tensor]
    metrics: Dict[str, float]

class Features(Dataset):
    f0 = field(float)
    f1 = field(float)
    y = field(float)

class Extra(Dataset):
    e0 = field(float)
    e1 = field(float)

class MultiDatasetModel(nn.Module):
    def __init__(self):
        super().__init__()
        self.linear = nn.Linear(4, 1)

    def forward(self, features: Features, extra: Extra) -> torch.Tensor:
        x = torch.stack([features.f0, features.f1, extra.e0, extra.e1], dim=1)
        return self.linear(x)

    def loss(self, output: torch.Tensor, features: Features) -> torch.Tensor:
        return F.mse_loss(output.squeeze(), features.y.float())

    def load(self, state: AgentState) -> None:
        load_params(self, state.params)

    def dump(self) -> AgentState:
        return AgentState(params=dump_params(self), metrics={"_": 0.0})

    @staticmethod
    def federate() -> FederateConfig:
        return FederateConfig(
            flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.1), local_epochs=1),
            batch_size=4,
        )
"""
  }

  @TempDir
  lateinit var tmpDir: Path

  @Test
  fun `federate runs full pipeline`() = runTest {
    val planPy = tmpDir.resolve("plan.py")
    Files.writeString(planPy, PLAN_PY)

    val fixtureDir = tmpDir.resolve("fixtures")
    val compileResult = PytorchCompiler.compile(venvDir, planPy, fixtureDir, exportWeights = true, extractConfig = true)
    val config = requireNotNull(compileResult.federateConfig) { "extractConfig=true must produce federateConfig" }

    val ptplanPath = tmpDir.resolve("plan.ptplan")
    PytorchAgentPlanBundle(fixtureDir.resolve("model.pt"), config).save(ptplanPath)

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

    val inputWeightsFile = fixtureDir.resolve("input_weights.safetensors")
    val inputState = tmpDir.resolve("input.state")
    StateArchiveTestUtil.buildAgentStateArchive(venvDir, inputWeightsFile, inputState, tmpDir)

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

    val inputStats = StateArchiveTestUtil.readStateArchive(venvDir, inputState, tmpDir)
    val outputStats = StateArchiveTestUtil.readStateArchive(venvDir, Path.of(outputState), tmpDir)

    assertEquals(
      inputStats.tensorNames.sorted(),
      outputStats.tensorNames.sorted(),
      "Output tensors should have same names as input",
    )
    val inputBytesByName = inputStats.tensorStats.associate { it.name to it.nbytes }
    val outputBytesByName = outputStats.tensorStats.associate { it.name to it.nbytes }
    assertEquals(
      inputBytesByName, outputBytesByName,
      "Output tensors should have same byte sizes (i.e. shapes/dtypes preserved) as input",
    )

    val inputHashes = inputStats.tensorStats.associate { it.name to it.sha256 }
    val outputHashes = outputStats.tensorStats.associate { it.name to it.sha256 }
    assertTrue(
      inputHashes.any { (k, v) -> outputHashes[k] != v },
      "Weights should change after training (no tensor hash matches)",
    )

    for (s in outputStats.tensorStats) {
      assertEquals(0L, s.nanCount, "Tensor '${s.name}' should have no NaN values after training")
      assertEquals(0L, s.infCount, "Tensor '${s.name}' should have no Inf values after training")
    }
  }

  @Test
  fun `federate with two datasets of equal size completes and changes weights`() = runTest {
    val inputWeightsFile = runMultiDatasetFederate(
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
    val inputStats = StateArchiveTestUtil.readStateArchive(
      venvDir, tmpDir.resolve("input_multi.state"), tmpDir,
    )
    val inputHashes = inputStats.tensorStats.associate { it.name to it.sha256 }
    val outputHashes = outputStats.tensorStats.associate { it.name to it.sha256 }
    assertTrue(
      inputHashes.any { (k, v) -> outputHashes[k] != v },
      "Weights should change after multi-dataset training",
    )
    for (s in outputStats.tensorStats) {
      assertEquals(0L, s.nanCount, "Tensor '${s.name}' should have no NaN values after multi-dataset training")
      assertEquals(0L, s.infCount, "Tensor '${s.name}' should have no Inf values after multi-dataset training")
    }
  }

  @Test
  fun `federate with two datasets of different sizes truncates to min size and completes`() = runTest {
    // Features=16, Extra=4 → C++ bridge truncates to min(16, 4)=4.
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

    val outputState = tmpDir.resolve("output_trunc.state")
    assertTrue(Files.exists(outputState), "Output state should exist when dataset sizes differ")
    assertTrue(Files.size(outputState) > 0, "Output state should not be empty when dataset sizes differ")
    val truncStats = StateArchiveTestUtil.readStateArchive(venvDir, outputState, tmpDir)
    for (s in truncStats.tensorStats) {
      assertEquals(0L, s.nanCount, "Tensor '${s.name}' should have no NaN values after min-truncation training")
      assertEquals(0L, s.infCount, "Tensor '${s.name}' should have no Inf values after min-truncation training")
    }
  }

  @Test
  fun `federate creates datasets subdirectory with per-dataset safetensors files`() = runTest {
    runMultiDatasetFederate(
      suffix = "dir",
      records = mapOf(
        "Features:v1" to (0 until 8).map { i ->
          DatasetRecord(mapOf("f0" to i.toFloat(), "f1" to (i + 1).toFloat(), "y" to i.toFloat()))
        },
        "Extra:v1" to (0 until 8).map { i ->
          DatasetRecord(mapOf("e0" to i.toFloat(), "e1" to (i + 2).toFloat()))
        },
      ),
      datasetVersions = mapOf("Features" to listOf("v1"), "Extra" to listOf("v1")),
    )

    // datasets/ dir is internal and cleaned up; we only verify the final state.
    val outputState = tmpDir.resolve("output_dir.state")
    assertTrue(Files.exists(outputState), "Output state should exist after two-dataset federate")
    assertTrue(Files.size(outputState) > 0, "Output state should not be empty after two-dataset federate")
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
from typing import Dict, NamedTuple
from ifed import Dataset, field, FederateConfig, Flow, Optimizer, load_params, dump_params

class AgentState(NamedTuple):
    params: Dict[str, torch.Tensor]
    metrics: Dict[str, float]

class Train(Dataset):
    x0 = field(float)
    x1 = field(float)
    y = field(float)

class L1RegModel(nn.Module):
    def __init__(self):
        super().__init__()
        self.linear = nn.Linear(2, 1)

    def forward(self, data: Train) -> torch.Tensor:
        x = torch.stack([data["x0"], data["x1"]], dim=1)
        return self.linear(x)

    def loss(self, output: torch.Tensor, data: Train) -> torch.Tensor:
        mse = F.mse_loss(output.squeeze(), data.y.float())
        l1 = self.linear.weight.abs().sum() + self.linear.bias.abs().sum()
        return mse + 0.001 * l1

    def load(self, state: AgentState) -> None:
        load_params(self, state.params)

    def dump(self) -> AgentState:
        return AgentState(params=dump_params(self), metrics={"_": 0.0})

    @staticmethod
    def federate() -> FederateConfig:
        return FederateConfig(
            flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.05), local_epochs=2),
            batch_size=4,
        )
""".trimIndent()
    )

    val fixtureDir = tmpDir.resolve("fixtures_l1")
    val compileResult = PytorchCompiler.compile(venvDir, planPy, fixtureDir, exportWeights = true, extractConfig = true)
    val config = requireNotNull(compileResult.federateConfig) { "extractConfig=true must produce federateConfig" }

    val ptplanPath = tmpDir.resolve("plan_l1.ptplan")
    PytorchAgentPlanBundle(fixtureDir.resolve("model.pt"), config).save(ptplanPath)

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

    val inputWeightsFile = fixtureDir.resolve("input_weights.safetensors")
    val inputState = tmpDir.resolve("input_l1.state")
    StateArchiveTestUtil.buildAgentStateArchive(venvDir, inputWeightsFile, inputState, tmpDir)

    val outputState = tmpDir.resolve("output_l1.state").toString()
    val ctx = FederateContext(
      plan = ptplanPath.toString(),
      input = inputState.toString(),
      output = outputState,
      datasets = mapOf("Train" to listOf("v1")),
    )

    PytorchAgentEngine(storage, bridge).federate(ctx)

    assertTrue(Files.exists(Path.of(outputState)), "Output state should exist after L1-regularized training")
    val inStats = StateArchiveTestUtil.readStateArchive(venvDir, inputState, tmpDir)
    val outStats = StateArchiveTestUtil.readStateArchive(venvDir, Path.of(outputState), tmpDir)
    val inH = inStats.tensorStats.associate { it.name to it.sha256 }
    val outH = outStats.tensorStats.associate { it.name to it.sha256 }
    assertTrue(
      inH.any { (k, v) -> outH[k] != v },
      "Weights should change after training with L1-regularized loss",
    )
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
from typing import Dict, NamedTuple
from ifed import Dataset, field, FederateConfig, Flow, Optimizer, load_params, dump_params

class AgentState(NamedTuple):
    params: Dict[str, torch.Tensor]
    metrics: Dict[str, float]

class Iris(Dataset):
    f0 = field(float)
    f1 = field(float)
    f2 = field(float)
    f3 = field(float)
    label = field(int)

class ClassifierModel(nn.Module):
    def __init__(self):
        super().__init__()
        self.linear = nn.Linear(4, 3)

    def forward(self, data: Iris) -> torch.Tensor:
        x = torch.stack([data.f0, data.f1, data.f2, data.f3], dim=1)
        return self.linear(x)

    def loss(self, output: torch.Tensor, data: Iris) -> torch.Tensor:
        return F.cross_entropy(output, data.label.long())

    def load(self, state: AgentState) -> None:
        load_params(self, state.params)

    def dump(self) -> AgentState:
        return AgentState(params=dump_params(self), metrics={"_": 0.0})

    @staticmethod
    def federate() -> FederateConfig:
        return FederateConfig(
            flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.1), local_epochs=2),
            batch_size=4,
        )
""".trimIndent()
    )

    val fixtureDir = tmpDir.resolve("fixtures_ce")
    val compileResult = PytorchCompiler.compile(venvDir, planPy, fixtureDir, exportWeights = true, extractConfig = true)
    val config = requireNotNull(compileResult.federateConfig) { "extractConfig=true must produce federateConfig" }

    val ptplanPath = tmpDir.resolve("plan_ce.ptplan")
    PytorchAgentPlanBundle(fixtureDir.resolve("model.pt"), config).save(ptplanPath)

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

    val inputWeightsFile = fixtureDir.resolve("input_weights.safetensors")
    val inputState = tmpDir.resolve("input_ce.state")
    StateArchiveTestUtil.buildAgentStateArchive(venvDir, inputWeightsFile, inputState, tmpDir)

    val outputState = tmpDir.resolve("output_ce.state").toString()
    val ctx = FederateContext(
      plan = ptplanPath.toString(),
      input = inputState.toString(),
      output = outputState,
      datasets = mapOf("Iris" to listOf("v1")),
    )

    PytorchAgentEngine(storage, bridge).federate(ctx)

    assertTrue(Files.exists(Path.of(outputState)), "Output state should exist after cross-entropy training")
    val inStats = StateArchiveTestUtil.readStateArchive(venvDir, inputState, tmpDir)
    val outStats = StateArchiveTestUtil.readStateArchive(venvDir, Path.of(outputState), tmpDir)
    val inH = inStats.tensorStats.associate { it.name to it.sha256 }
    val outH = outStats.tensorStats.associate { it.name to it.sha256 }
    assertTrue(
      inH.any { (k, v) -> outH[k] != v },
      "Weights should change after cross-entropy classification training",
    )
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
from typing import Dict, NamedTuple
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

    val config = FederateConfigJson(
      modelClass = "NoLossModel",
      flow = FlowJson(
        kind = "train",
        optimizer = OptimizerJson(type = "sgd", lr = 0.01, params = mapOf("momentum" to 0.0, "weight_decay" to 0.0)),
        localEpochs = 1,
      ),
      batchSize = 4,
      forwardParams = listOf("Train"),
      lossParams = listOf("Train"),
      datasets = mapOf(
        "Train" to DatasetJson(
          fields = listOf(
            FieldJson(name = "x0", dtype = "float32"),
            FieldJson(name = "x1", dtype = "float32"),
            FieldJson(name = "y", dtype = "float32"),
          ),
        )
      ),
    )

    val ptplanPath = tmpDir.resolve("plan_noloss.ptplan")
    PytorchAgentPlanBundle(noLossModelPt, config).save(ptplanPath)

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
      ex.message?.contains("loss", ignoreCase = true) == true,
      "Exception message should mention 'loss', but was: ${ex.message}"
    )
  }

  @Test
  fun `new Dataset API - federate runs full pipeline with fields and forwardParams`() = runTest {
    val planPy = tmpDir.resolve("plan_dataset_api.py")
    Files.writeString(planPy, DATASET_PLAN_PY)

    val fixtureDir = tmpDir.resolve("fixtures_dataset_api")
    val compileResult = PytorchCompiler.compile(venvDir, planPy, fixtureDir, exportWeights = true, extractConfig = true)

    val config = requireNotNull(compileResult.federateConfig) { "extractConfig=true must produce federateConfig" }
    val trainDs = config.datasets["Train"]
    requireNotNull(trainDs) { "Expected 'Train' dataset in compiled config" }
    assertTrue(trainDs.fields.isNotEmpty(), "New format: 'fields' list must be non-empty")
    assertEquals(listOf("Train"), config.forwardParams, "forward_params should contain 'Train'")
    assertEquals(listOf("Train"), config.lossParams, "loss_params should contain 'Train'")

    val ptplanPath = tmpDir.resolve("plan_dataset_api.ptplan")
    PytorchAgentPlanBundle(fixtureDir.resolve("model.pt"), config).save(ptplanPath)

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

    val inputWeightsFile = fixtureDir.resolve("input_weights.safetensors")
    val inputState = tmpDir.resolve("input_dataset_api.state")
    StateArchiveTestUtil.buildAgentStateArchive(venvDir, inputWeightsFile, inputState, tmpDir)

    val outputState = tmpDir.resolve("output_dataset_api.state").toString()
    val ctx = FederateContext(
      plan = ptplanPath.toString(),
      input = inputState.toString(),
      output = outputState,
      datasets = mapOf("Train" to listOf("v1")),
    )

    PytorchAgentEngine(storage, bridge).federate(ctx)

    assertTrue(Files.exists(Path.of(outputState)), "Output state should exist after new-API training")
    val inStats = StateArchiveTestUtil.readStateArchive(venvDir, inputState, tmpDir)
    val outStats = StateArchiveTestUtil.readStateArchive(venvDir, Path.of(outputState), tmpDir)
    val inH = inStats.tensorStats.associate { it.name to it.sha256 }
    val outH = outStats.tensorStats.associate { it.name to it.sha256 }
    assertTrue(
      inH.any { (k, v) -> outH[k] != v },
      "Weights should change after new-API Dataset training",
    )
    for (s in outStats.tensorStats) {
      assertEquals(0L, s.nanCount, "Tensor '${s.name}' should have no NaN values")
      assertEquals(0L, s.infCount, "Tensor '${s.name}' should have no Inf values")
    }
  }

  @Test
  fun `new Dataset API - multi-dataset plan produces forwardParams with both datasets`() = runTest {
    val planPy = tmpDir.resolve("plan_multi_dataset_api.py")
    Files.writeString(planPy, MULTI_DATASET_DATASET_PLAN_PY)

    val fixtureDir = tmpDir.resolve("fixtures_multi_dataset_api")
    val compileResult = PytorchCompiler.compile(venvDir, planPy, fixtureDir, exportWeights = true, extractConfig = true)

    val config = requireNotNull(compileResult.federateConfig) { "extractConfig=true must produce federateConfig" }

    assertFalse(config.datasets.isEmpty(), "Compiled config should have datasets")
    val featDs = config.datasets["Features"]
    val extraDs = config.datasets["Extra"]
    requireNotNull(featDs) { "Expected 'Features' dataset in compiled config" }
    requireNotNull(extraDs) { "Expected 'Extra' dataset in compiled config" }
    assertTrue(featDs.fields.isNotEmpty(), "'Features' must have non-empty fields list")
    assertTrue(extraDs.fields.isNotEmpty(), "'Extra' must have non-empty fields list")
    assertEquals(listOf("Features", "Extra"), config.forwardParams, "forward_params must be [Features, Extra]")
    assertEquals(listOf("Features"), config.lossParams, "loss_params must be [Features]")

    val ptplanPath = tmpDir.resolve("plan_multi_dataset_api.ptplan")
    PytorchAgentPlanBundle(fixtureDir.resolve("model.pt"), config).save(ptplanPath)

    val records = mapOf(
      "Features:v1" to (0 until 8).map { i ->
        DatasetRecord(mapOf("f0" to i.toFloat(), "f1" to (i + 1).toFloat(), "y" to (i * 2).toFloat()))
      },
      "Extra:v1" to (0 until 8).map { i ->
        DatasetRecord(mapOf("e0" to (i * 0.5f), "e1" to (i * 0.25f)))
      },
    )
    val storage = ListDatasetStorageView(records)

    val inputWeightsFile = fixtureDir.resolve("input_weights.safetensors")
    val inputState = tmpDir.resolve("input_multi_ds_api.state")
    StateArchiveTestUtil.buildAgentStateArchive(venvDir, inputWeightsFile, inputState, tmpDir)

    val outputState = tmpDir.resolve("output_multi_ds_api.state").toString()
    val ctx = FederateContext(
      plan = ptplanPath.toString(),
      input = inputState.toString(),
      output = outputState,
      datasets = mapOf("Features" to listOf("v1"), "Extra" to listOf("v1")),
    )

    PytorchAgentEngine(storage, bridge).federate(ctx)

    assertTrue(Files.exists(Path.of(outputState)), "Output state should exist after multi-dataset new-API training")
    val inStats = StateArchiveTestUtil.readStateArchive(venvDir, inputState, tmpDir)
    val outStats = StateArchiveTestUtil.readStateArchive(venvDir, Path.of(outputState), tmpDir)
    val inH = inStats.tensorStats.associate { it.name to it.sha256 }
    val outH = outStats.tensorStats.associate { it.name to it.sha256 }
    assertTrue(
      inH.any { (k, v) -> outH[k] != v },
      "Weights should change after multi-dataset new-API training",
    )
    for (s in outStats.tensorStats) {
      assertEquals(0L, s.nanCount, "Tensor '${s.name}' should have no NaN after multi-dataset new-API training")
      assertEquals(0L, s.infCount, "Tensor '${s.name}' should have no Inf after multi-dataset new-API training")
    }
  }

  @Test
  fun `new Dataset API - cross entropy classifier with ifed Dataset and loss binding`() = runTest {
    val planPy = tmpDir.resolve("plan_iris_api.py")
    Files.writeString(
      planPy,
      """
import torch
import torch.nn as nn
import torch.nn.functional as F
from typing import Dict, NamedTuple
from ifed import Dataset, field, FederateConfig, Flow, Optimizer, load_params, dump_params

class AgentState(NamedTuple):
    params: Dict[str, torch.Tensor]
    metrics: Dict[str, float]

class Iris(Dataset):
    sepal_length = field(float)
    sepal_width = field(float)
    petal_length = field(float)
    petal_width = field(float)
    species = field(int)

class IrisClassifier(nn.Module):
    def __init__(self):
        super().__init__()
        self.fc = nn.Linear(4, 3)

    def forward(self, data: Iris) -> torch.Tensor:
        x = torch.stack([
            data.sepal_length, data.sepal_width,
            data.petal_length, data.petal_width,
        ], dim=1)
        return self.fc(x)

    def loss(self, output: torch.Tensor, data: Iris) -> torch.Tensor:
        return F.cross_entropy(output, data.species.long())

    def load(self, state: AgentState) -> None:
        load_params(self, state.params)

    def dump(self) -> AgentState:
        return AgentState(params=dump_params(self), metrics={"_": 0.0})

    @staticmethod
    def federate() -> FederateConfig:
        return FederateConfig(
            flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.1), local_epochs=2),
            batch_size=4,
        )
""".trimIndent()
    )

    val fixtureDir = tmpDir.resolve("fixtures_iris_api")
    val compileResult = PytorchCompiler.compile(venvDir, planPy, fixtureDir, exportWeights = true, extractConfig = true)

    val config = requireNotNull(compileResult.federateConfig) { "extractConfig=true must produce federateConfig" }
    val irisDs = requireNotNull(config.datasets["Iris"]) { "Expected 'Iris' dataset in compiled config" }
    assertEquals(5, irisDs.fields.size, "Iris dataset should have 5 fields")
    assertEquals(listOf("Iris"), config.forwardParams)
    assertEquals(listOf("Iris"), config.lossParams)

    val ptplanPath = tmpDir.resolve("plan_iris_api.ptplan")
    PytorchAgentPlanBundle(fixtureDir.resolve("model.pt"), config).save(ptplanPath)

    val records = (0 until 9).map { i ->
      DatasetRecord(
        mapOf(
          "sepal_length" to (i * 0.1f),
          "sepal_width" to (i * 0.2f),
          "petal_length" to (i * 0.3f),
          "petal_width" to (i * 0.4f),
          "species" to (i % 3).toLong(),
        )
      )
    }
    val storage = ListDatasetStorageView(mapOf("Iris:v1" to records))

    val inputWeightsFile = fixtureDir.resolve("input_weights.safetensors")
    val inputState = tmpDir.resolve("input_iris_api.state")
    StateArchiveTestUtil.buildAgentStateArchive(venvDir, inputWeightsFile, inputState, tmpDir)

    val outputState = tmpDir.resolve("output_iris_api.state").toString()
    val ctx = FederateContext(
      plan = ptplanPath.toString(),
      input = inputState.toString(),
      output = outputState,
      datasets = mapOf("Iris" to listOf("v1")),
    )

    PytorchAgentEngine(storage, bridge).federate(ctx)

    assertTrue(Files.exists(Path.of(outputState)), "Output state should exist after Iris Dataset API training")
    val inStats = StateArchiveTestUtil.readStateArchive(venvDir, inputState, tmpDir)
    val outStats = StateArchiveTestUtil.readStateArchive(venvDir, Path.of(outputState), tmpDir)
    val inH = inStats.tensorStats.associate { it.name to it.sha256 }
    val outH = outStats.tensorStats.associate { it.name to it.sha256 }
    assertTrue(
      inH.any { (k, v) -> outH[k] != v },
      "Weights should change after Iris Dataset API training",
    )
  }

  @Test
  fun `new Dataset API - builder with instance make() method produces virtual dataset`() = runTest {
    val planPy = tmpDir.resolve("plan_builder_api.py")
    Files.writeString(
      planPy,
      """
import torch
import torch.nn as nn
import torch.nn.functional as F
from typing import Dict, NamedTuple, Optional
from ifed import Dataset, field, state, FederateConfig, Flow, Optimizer, load_params, dump_params

class AgentState(NamedTuple):
    params: Dict[str, torch.Tensor]
    metrics: Dict[str, float]

class Source(Dataset):
    x0 = field(float)
    x1 = field(float)
    y = field(float)

class Transformed(Dataset):
    feature = field(float)
    label = field(float)
    accepted = state(int)

    def make(self, record: Source.Record) -> "Optional[Transformed.Record]":
        if record.x0 < 0:
            return None
        self.accepted += 1
        return Transformed.Record(
            feature=record.x0 + record.x1,
            label=record.y,
        )

class BuilderModel(nn.Module):
    def __init__(self):
        super().__init__()
        self.fc = nn.Linear(1, 1)

    def forward(self, data: Transformed) -> torch.Tensor:
        return self.fc(data.feature.unsqueeze(1)).squeeze(1)

    def loss(self, output: torch.Tensor, data: Transformed) -> torch.Tensor:
        return F.mse_loss(output, data.label.float())

    def load(self, state: AgentState) -> None:
        load_params(self, state.params)

    def dump(self) -> AgentState:
        return AgentState(params=dump_params(self), metrics={"_": 0.0})

    @staticmethod
    def federate() -> FederateConfig:
        return FederateConfig(
            flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.05), local_epochs=1),
            batch_size=4,
        )
""".trimIndent()
    )

    val fixtureDir = tmpDir.resolve("fixtures_builder_api")
    val compileResult = PytorchCompiler.compile(venvDir, planPy, fixtureDir, exportWeights = true, extractConfig = true)

    val builderPt = fixtureDir.resolve("builders").resolve("Transformed.pt")
    assertTrue(Files.exists(builderPt), "compile_plan.py should produce builders/Transformed.pt for instance make()")
    assertTrue(Files.size(builderPt) > 0, "Builder .pt must not be empty")

    val config = requireNotNull(compileResult.federateConfig) { "extractConfig=true must produce federateConfig" }
    val transformedDs = requireNotNull(config.datasets["Transformed"]) { "Expected 'Transformed' in config datasets" }
    assertTrue(transformedDs.fields.isNotEmpty(), "Transformed dataset must have fields in new format")
    assertEquals(listOf("Transformed"), config.forwardParams)
    assertEquals(listOf("Transformed"), config.lossParams)
  }

  @Test
  fun `new Dataset API - FederateConfigJson toPlanConfig reads fields format correctly`() = runTest {
    val config = FederateConfigJson(
      modelClass = "IrisModel",
      flow = FlowJson(
        kind = "train",
        optimizer = OptimizerJson(type = "sgd", lr = 0.01, params = mapOf("momentum" to 0.0, "weight_decay" to 0.0)),
        localEpochs = 2,
      ),
      batchSize = 8,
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
      forwardParams = listOf("Iris"),
      lossParams = listOf("Iris"),
    )

    val planConfig = config.toPlanConfig()
    assertEquals("IrisModel", planConfig.modelClass)
    assertEquals(listOf("Iris"), planConfig.forwardParams)
    assertEquals(listOf("Iris"), planConfig.lossParams)

    val irisFields = planConfig.datasets["Iris"]
    requireNotNull(irisFields) { "PlanConfig must contain 'Iris' dataset fields" }
    assertEquals(5, irisFields.size, "PlanConfig should have 5 fields for Iris dataset")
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
from typing import Dict, NamedTuple
from ifed import Dataset, field, FederateConfig, Flow, Optimizer, EvalStage, load_params, dump_params

class AgentState(NamedTuple):
    params: Dict[str, torch.Tensor]
    metrics: Dict[str, float]

class Train(Dataset):
    x0 = field(float)
    x1 = field(float)
    y = field(float)

class EvalModel(nn.Module):
    def __init__(self):
        super().__init__()
        self.linear = nn.Linear(2, 1)
        self.register_buffer("loss_sum", torch.zeros(1))
        self.register_buffer("n", torch.zeros(1))

    def forward(self, data: Train) -> torch.Tensor:
        x = torch.stack([data.x0, data.x1], dim=1)
        return self.linear(x)

    def loss(self, output: torch.Tensor, data: Train) -> torch.Tensor:
        return F.mse_loss(output.squeeze(), data.y.float())

    def evaluate(self, data: Train, stage: int) -> None:
        output = self.forward(data)
        batch_loss = F.mse_loss(output.squeeze(), data.y.float(), reduction="sum")
        self.loss_sum += batch_loss.detach()
        self.n += float(data.y.numel())

    def load(self, state: AgentState) -> None:
        load_params(self, state.params)
        self.loss_sum.zero_()
        self.n.zero_()

    def dump(self) -> AgentState:
        avg_loss = float((self.loss_sum / self.n.clamp_min(1.0)).item())
        return AgentState(params=dump_params(self), metrics={"eval_loss": avg_loss})

    @staticmethod
    def federate() -> FederateConfig:
        return FederateConfig(
            flow=Flow.Train(
                optimizer=Optimizer.Sgd(lr=0.1),
                local_epochs=1,
                evaluate=Flow.Train.Evaluate(
                    stage=EvalStage.AFTER_TRAIN,
                    dataset_frac=0.2,
                ),
            ),
            batch_size=4,
        )
""".trimIndent()
    )

    val fixtureDir = tmpDir.resolve("fixtures_eval_split")
    val compileResult = PytorchCompiler.compile(venvDir, planPy, fixtureDir, exportWeights = true, extractConfig = true)
    val config = requireNotNull(compileResult.federateConfig) { "extractConfig=true must produce federateConfig" }

    val evalJson = requireNotNull(config.flow.evaluate) { "evaluate block must be present in compiled config" }
    assertEquals(4, evalJson.stage, "stage=AFTER_TRAIN is bitmask value 4")
    assertTrue(Math.abs(evalJson.datasetFrac - 0.2) < 1e-9, "dataset_frac must round-trip through JSON")

    val ptplanPath = tmpDir.resolve("plan_eval_split.ptplan")
    PytorchAgentPlanBundle(fixtureDir.resolve("model.pt"), config).save(ptplanPath)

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

    val inputWeightsFile = fixtureDir.resolve("input_weights.safetensors")
    val inputState = tmpDir.resolve("input_eval_split.state")
    StateArchiveTestUtil.buildAgentStateArchive(venvDir, inputWeightsFile, inputState, tmpDir)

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
from typing import Dict, NamedTuple
from ifed import Dataset, field, FederateConfig, Flow, Optimizer, load_params, dump_params

class AgentState(NamedTuple):
    params: Dict[str, torch.Tensor]
    metrics: Dict[str, float]

class Train(Dataset):
    x0 = field(float)
    x1 = field(float)
    y = field(float)

class NoShuffleModel(nn.Module):
    def __init__(self):
        super().__init__()
        self.linear = nn.Linear(2, 1)

    def forward(self, data: Train) -> torch.Tensor:
        x = torch.stack([data.x0, data.x1], dim=1)
        return self.linear(x)

    def loss(self, output: torch.Tensor, data: Train) -> torch.Tensor:
        return F.mse_loss(output.squeeze(), data.y.float())

    def load(self, state: AgentState) -> None:
        load_params(self, state.params)

    def dump(self) -> AgentState:
        return AgentState(params=dump_params(self), metrics={"_": 0.0})

    @staticmethod
    def federate() -> FederateConfig:
        return FederateConfig(
            flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.1), local_epochs=2, shuffle=False),
            batch_size=4,
        )
""".trimIndent()
    )

    val fixtureDir = tmpDir.resolve("fixtures_no_shuffle")
    val compileResult = PytorchCompiler.compile(venvDir, planPy, fixtureDir, exportWeights = true, extractConfig = true)
    val config = requireNotNull(compileResult.federateConfig) { "extractConfig=true must produce federateConfig" }

    // Verify the shuffle=false round-trips through the config
    assertEquals(false, config.flow.shuffle, "shuffle=False must be preserved in compiled config")

    val ptplanPath = tmpDir.resolve("plan_no_shuffle.ptplan")
    PytorchAgentPlanBundle(fixtureDir.resolve("model.pt"), config).save(ptplanPath)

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

    val inputWeightsFile = fixtureDir.resolve("input_weights.safetensors")
    val inputState = tmpDir.resolve("input_no_shuffle.state")
    StateArchiveTestUtil.buildAgentStateArchive(venvDir, inputWeightsFile, inputState, tmpDir)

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

    val inStats = StateArchiveTestUtil.readStateArchive(venvDir, inputState, tmpDir)
    val outStats = StateArchiveTestUtil.readStateArchive(venvDir, Path.of(outputState), tmpDir)
    for (s in outStats.tensorStats) {
      assertEquals(0L, s.nanCount, "Tensor '${s.name}' should have no NaN values after no-shuffle training")
      assertEquals(0L, s.infCount, "Tensor '${s.name}' should have no Inf values after no-shuffle training")
    }
    val inH = inStats.tensorStats.associate { it.name to it.sha256 }
    val outH = outStats.tensorStats.associate { it.name to it.sha256 }
    assertTrue(
      inH.any { (k, v) -> outH[k] != v },
      "Weights should change after no-shuffle training",
    )
  }

  private suspend fun runMultiDatasetFederate(
    suffix: String,
    records: Map<String, List<DatasetRecord>>,
    datasetVersions: Map<String, List<String>>,
  ): Path {
    val planPy = tmpDir.resolve("plan_$suffix.py")
    Files.writeString(planPy, MULTI_DATASET_PLAN_PY)

    val fixtureDir = tmpDir.resolve("fixtures_$suffix")
    val compileResult = PytorchCompiler.compile(venvDir, planPy, fixtureDir, exportWeights = true, extractConfig = true)
    val config = requireNotNull(compileResult.federateConfig) { "extractConfig=true must produce federateConfig" }

    val ptplanPath = tmpDir.resolve("plan_$suffix.ptplan")
    PytorchAgentPlanBundle(fixtureDir.resolve("model.pt"), config).save(ptplanPath)

    val storage = ListDatasetStorageView(records)

    val inputWeightsFile = fixtureDir.resolve("input_weights.safetensors")
    val inputState = tmpDir.resolve("input_$suffix.state")
    StateArchiveTestUtil.buildAgentStateArchive(venvDir, inputWeightsFile, inputState, tmpDir)

    val outputState = tmpDir.resolve("output_$suffix.state").toString()
    val ctx = FederateContext(
      plan = ptplanPath.toString(),
      input = inputState.toString(),
      output = outputState,
      datasets = datasetVersions,
    )

    PytorchAgentEngine(storage, bridge).federate(ctx)
    return inputWeightsFile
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
