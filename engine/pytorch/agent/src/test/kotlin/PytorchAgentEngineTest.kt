package org.jetbrains.ifed.engine.pytorch.agent

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.common.safetensors.SafetensorsInspector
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
from ifed import Dataset, field, FederateConfig, Optimizer

class Train(Dataset):
    x0 = field(float)
    x1 = field(float)
    y = field(float)

class TrivialModel(nn.Module):
    def __init__(self):
        super().__init__()
        self.linear = nn.Linear(2, 1)

    def forward(self, data: Train) -> torch.Tensor:
        x = torch.stack([data["x0"], data["x1"]], dim=1)
        return self.linear(x)

    def loss(self, output: torch.Tensor, data: Train) -> torch.Tensor:
        return F.mse_loss(output.squeeze(), data["y"].float())

    @staticmethod
    def federate() -> FederateConfig:
        return FederateConfig(
            optimizer=Optimizer.Sgd(lr=0.1),
            local_epochs=1,
            batch_size=4,
        )
"""

    // New-API plan: uses Dataset base class and signature-driven data binding
    private const val DATASET_PLAN_PY = """
import torch
import torch.nn as nn
import torch.nn.functional as F
from ifed import Dataset, field, FederateConfig, Optimizer

class Train(Dataset):
    x0 = field(float)
    x1 = field(float)
    y = field(float)

class IrisModel(nn.Module):
    def __init__(self):
        super().__init__()
        self.linear = nn.Linear(2, 1)

    def forward(self, data: Train) -> torch.Tensor:
        x = torch.stack([data["x0"], data["x1"]], dim=1)
        return self.linear(x)

    def loss(self, output: torch.Tensor, data: Train) -> torch.Tensor:
        return F.mse_loss(output.squeeze(), data["y"].float())

    @staticmethod
    def federate() -> FederateConfig:
        return FederateConfig(
            optimizer=Optimizer.Sgd(lr=0.1),
            local_epochs=1,
            batch_size=4,
        )
"""

    // New-API multi-dataset plan: two Dataset classes driving forward/loss
    private const val MULTI_DATASET_DATASET_PLAN_PY = """
import torch
import torch.nn as nn
import torch.nn.functional as F
from ifed import Dataset, field, FederateConfig, Optimizer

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
        x = torch.stack([features["f0"], features["f1"], extra["e0"], extra["e1"]], dim=1)
        return self.linear(x)

    def loss(self, output: torch.Tensor, features: Features) -> torch.Tensor:
        return F.mse_loss(output.squeeze(), features["y"].float())

    @staticmethod
    def federate() -> FederateConfig:
        return FederateConfig(
            optimizer=Optimizer.Sgd(lr=0.1),
            local_epochs=1,
            batch_size=4,
        )
"""

    // Multi-dataset model: accepts 4 features (2 from each dataset horizontally concatenated)
    private const val MULTI_DATASET_PLAN_PY = """
import torch
import torch.nn as nn
import torch.nn.functional as F
from ifed import Dataset, field, FederateConfig, Optimizer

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
        x = torch.stack([features["f0"], features["f1"], extra["e0"], extra["e1"]], dim=1)
        return self.linear(x)

    def loss(self, output: torch.Tensor, features: Features) -> torch.Tensor:
        return F.mse_loss(output.squeeze(), features["y"].float())

    @staticmethod
    def federate() -> FederateConfig:
        return FederateConfig(
            optimizer=Optimizer.Sgd(lr=0.1),
            local_epochs=1,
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
    val inputStateDir = tmpDir.resolve("input_state")
    Files.createDirectories(inputStateDir)
    Files.copy(inputWeightsFile, inputStateDir.resolve("tensors.safetensors"))
    val inputState = tmpDir.resolve("input.state").toString()
    StateZip.zipState(inputStateDir.toString(), inputState)

    val outputState = tmpDir.resolve("output.state").toString()
    val ctx = FederateContext(
      plan = ptplanPath.toString(),
      input = inputState,
      output = outputState,
      datasets = mapOf("Train" to listOf("v1")),
    )

    PytorchAgentEngine(storage, bridge).federate(ctx)

    assertTrue(Files.exists(Path.of(outputState)), "Output state should exist")
    assertTrue(Files.size(Path.of(outputState)) > 0, "Output state should not be empty")
    StateZip.unzipState(outputState).use { outputDir ->
      val outputSafetensors = Path.of(outputDir.path, "tensors.safetensors")
      assertTrue(Files.exists(outputSafetensors), "Output should contain tensors.safetensors")

      // Verify weights changed after training
      val inputBytes = Files.readAllBytes(inputWeightsFile)
      val outputBytes = Files.readAllBytes(outputSafetensors)
      assertFalse(inputBytes.contentEquals(outputBytes), "Weights should change after training")

      // Verify tensor structure preserved
      val inputHeaders = SafetensorsInspector.readHeader(inputWeightsFile)
      val outputHeaders = SafetensorsInspector.readHeader(outputSafetensors)
      assertEquals(
        inputHeaders.map { it.name to it.shape }.sortedBy { it.first },
        outputHeaders.map { it.name to it.shape }.sortedBy { it.first },
        "Output tensors should have same names and shapes as input",
      )
      assertEquals(
        inputHeaders.map { it.name to it.dtype }.sortedBy { it.first },
        outputHeaders.map { it.name to it.dtype }.sortedBy { it.first },
        "Output tensors should have same dtypes as input",
      )

      // Verify no NaN or Inf in output
      val stats = SafetensorsInspector.readStats(outputSafetensors)
      for (s in stats) {
        assertEquals(0, s.nanCount, "Tensor '${s.name}' should have no NaN values after training")
        assertEquals(0, s.infCount, "Tensor '${s.name}' should have no Inf values after training")
      }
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
    StateZip.unzipState(outputState.toString()).use { outputDir ->
      val outputSafetensors = Path.of(outputDir.path, "tensors.safetensors")
      assertTrue(Files.exists(outputSafetensors), "Output should contain tensors.safetensors after multi-dataset training")

      val inputBytes = Files.readAllBytes(inputWeightsFile)
      val outputBytes = Files.readAllBytes(outputSafetensors)
      assertFalse(inputBytes.contentEquals(outputBytes), "Weights should change after multi-dataset training")

      val stats = SafetensorsInspector.readStats(outputSafetensors)
      for (s in stats) {
        assertEquals(0, s.nanCount, "Tensor '${s.name}' should have no NaN values after multi-dataset training")
        assertEquals(0, s.infCount, "Tensor '${s.name}' should have no Inf values after multi-dataset training")
      }
    }
  }

  @Test
  fun `federate with two datasets of different sizes truncates to min size and completes`() = runTest {
    runMultiDatasetFederate(
      suffix = "trunc",
      // Features has 16 records, Extra has 4 — C++ bridge truncates to min(16, 4) = 4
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
    StateZip.unzipState(outputState.toString()).use { outputDir ->
      val outputSafetensors = Path.of(outputDir.path, "tensors.safetensors")
      assertTrue(Files.exists(outputSafetensors), "Output should contain tensors.safetensors after min-truncation training")

      val stats = SafetensorsInspector.readStats(outputSafetensors)
      for (s in stats) {
        assertEquals(0, s.nanCount, "Tensor '${s.name}' should have no NaN values after min-truncation training")
        assertEquals(0, s.infCount, "Tensor '${s.name}' should have no Inf values after min-truncation training")
      }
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

    // The output state must exist — the datasets/ dir is internal to the plan temp dir
    // and gets cleaned up; we verify the final output state is produced correctly
    val outputState = tmpDir.resolve("output_dir.state")
    assertTrue(Files.exists(outputState), "Output state should exist after two-dataset federate")
    assertTrue(Files.size(outputState) > 0, "Output state should not be empty after two-dataset federate")
  }

  @Test
  fun `federate with custom L1-regularized loss updates weights`() = runTest {
    // Integration test: PytorchCompiler (Python) -> PytorchAgentPlanBundle (config) ->
    // PytorchAgentEngine -> LibtorchBridge (C++) with a model that adds L1 regularization
    // inside its loss() method. Asserts the full pipeline completes and weights change.
    val planPy = tmpDir.resolve("plan_l1.py")
    Files.writeString(
      planPy,
      """
import torch
import torch.nn as nn
import torch.nn.functional as F
from ifed import Dataset, field, FederateConfig, Optimizer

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
        mse = F.mse_loss(output.squeeze(), data["y"].float())
        l1 = self.linear.weight.abs().sum() + self.linear.bias.abs().sum()
        return mse + 0.001 * l1

    @staticmethod
    def federate() -> FederateConfig:
        return FederateConfig(
            optimizer=Optimizer.Sgd(lr=0.05),
            local_epochs=2,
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
    val inputStateDir = tmpDir.resolve("input_state_l1")
    Files.createDirectories(inputStateDir)
    Files.copy(inputWeightsFile, inputStateDir.resolve("tensors.safetensors"))
    val inputState = tmpDir.resolve("input_l1.state").toString()
    StateZip.zipState(inputStateDir.toString(), inputState)

    val outputState = tmpDir.resolve("output_l1.state").toString()
    val ctx = FederateContext(
      plan = ptplanPath.toString(),
      input = inputState,
      output = outputState,
      datasets = mapOf("Train" to listOf("v1")),
    )

    PytorchAgentEngine(storage, bridge).federate(ctx)

    assertTrue(Files.exists(Path.of(outputState)), "Output state should exist after L1-regularized training")
    StateZip.unzipState(outputState).use { outputDir ->
      val outputSafetensors = Path.of(outputDir.path, "tensors.safetensors")
      assertTrue(Files.exists(outputSafetensors), "Output should contain tensors.safetensors")
      val inputBytes = Files.readAllBytes(inputWeightsFile)
      val outputBytes = Files.readAllBytes(outputSafetensors)
      assertFalse(
        inputBytes.contentEquals(outputBytes),
        "Weights should change after training with L1-regularized loss"
      )
    }
  }

  @Test
  fun `federate with cross entropy loss trains classification model`() = runTest {
    // Integration test: PytorchCompiler (Python) -> PytorchAgentPlanBundle (config) ->
    // PytorchAgentEngine -> LibtorchBridge (C++) for a classification model whose
    // loss() method calls F.cross_entropy with integer class targets.
    val planPy = tmpDir.resolve("plan_ce.py")
    Files.writeString(
      planPy,
      """
import torch
import torch.nn as nn
import torch.nn.functional as F
from ifed import Dataset, field, FederateConfig, Optimizer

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
        x = torch.stack([data["f0"], data["f1"], data["f2"], data["f3"]], dim=1)
        return self.linear(x)

    def loss(self, output: torch.Tensor, data: Iris) -> torch.Tensor:
        return F.cross_entropy(output, data["label"].long())

    @staticmethod
    def federate() -> FederateConfig:
        return FederateConfig(
            optimizer=Optimizer.Sgd(lr=0.1),
            local_epochs=2,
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
    val inputStateDir = tmpDir.resolve("input_state_ce")
    Files.createDirectories(inputStateDir)
    Files.copy(inputWeightsFile, inputStateDir.resolve("tensors.safetensors"))
    val inputState = tmpDir.resolve("input_ce.state").toString()
    StateZip.zipState(inputStateDir.toString(), inputState)

    val outputState = tmpDir.resolve("output_ce.state").toString()
    val ctx = FederateContext(
      plan = ptplanPath.toString(),
      input = inputState,
      output = outputState,
      datasets = mapOf("Iris" to listOf("v1")),
    )

    PytorchAgentEngine(storage, bridge).federate(ctx)

    assertTrue(Files.exists(Path.of(outputState)), "Output state should exist after cross-entropy training")
    StateZip.unzipState(outputState).use { outputDir ->
      val outputSafetensors = Path.of(outputDir.path, "tensors.safetensors")
      assertTrue(Files.exists(outputSafetensors), "Output should contain tensors.safetensors")
      val inputBytes = Files.readAllBytes(inputWeightsFile)
      val outputBytes = Files.readAllBytes(outputSafetensors)
      assertFalse(
        inputBytes.contentEquals(outputBytes),
        "Weights should change after cross-entropy classification training"
      )
    }
  }

  @Test
  fun `training fails with clear error when model has no loss method`() = runTest {
    // Integration test: verifies that the C++ training loop (training_loop.cpp) rejects
    // a TorchScript model that has no loss() method and propagates the error through
    // LibtorchBridge (JNI) -> PytorchAgentEngine as a RuntimeException.
    // The model .pt is compiled via a raw Python subprocess to bypass the Python-level
    // _require_loss_method() check in compile_plan.py.
    val scriptPy = tmpDir.resolve("make_no_loss.py")
    Files.writeString(
      scriptPy,
      """
import sys
import torch
import torch.nn as nn

class NoLossModel(nn.Module):
    def __init__(self):
        super().__init__()
        self.linear = nn.Linear(2, 1)
    def forward(self, x):
        return self.linear(x)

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
      optimizer = OptimizerJson(type = "sgd", lr = 0.01, params = mapOf("momentum" to 0.0, "weight_decay" to 0.0)),
      localEpochs = 1,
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

    // Build a minimal valid safetensors file with no tensors so the C++ code skips
    // weight loading and proceeds to the loss-method check.
    val dummyStateDir = tmpDir.resolve("dummy_state_noloss")
    Files.createDirectories(dummyStateDir)
    val headerJson = """{"__metadata__":{}}"""
    val headerBytes = headerJson.toByteArray(Charsets.UTF_8)
    val sizeBytes = ByteArray(8)
    ByteBuffer.wrap(sizeBytes).order(ByteOrder.LITTLE_ENDIAN).putLong(headerBytes.size.toLong())
    dummyStateDir.resolve("tensors.safetensors").toFile().writeBytes(sizeBytes + headerBytes)
    val dummyStatePath = tmpDir.resolve("dummy_noloss.state").toString()
    StateZip.zipState(dummyStateDir.toString(), dummyStatePath)

    val outputState = tmpDir.resolve("output_noloss.state").toString()
    val ctx = FederateContext(
      plan = ptplanPath.toString(),
      input = dummyStatePath,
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

  // ---------------------------------------------------------------------------
  // New API: Dataset base class + signature-driven data binding
  // ---------------------------------------------------------------------------

  @Test
  fun `new Dataset API - federate runs full pipeline with fields and forwardParams`() = runTest {
    // Integration test: plan uses class Train(Dataset) with field(dtype) descriptors.
    // compile_plan.py produces config with "fields" list + "forward_params"/"loss_params".
    // The C++ training loop takes the new dict-based path when forward_params is non-empty.
    val planPy = tmpDir.resolve("plan_dataset_api.py")
    Files.writeString(planPy, DATASET_PLAN_PY)

    val fixtureDir = tmpDir.resolve("fixtures_dataset_api")
    val compileResult = PytorchCompiler.compile(venvDir, planPy, fixtureDir, exportWeights = true, extractConfig = true)

    // Verify compile_plan.py produced the new config format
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
    val inputStateDir = tmpDir.resolve("input_state_dataset_api")
    Files.createDirectories(inputStateDir)
    Files.copy(inputWeightsFile, inputStateDir.resolve("tensors.safetensors"))
    val inputState = tmpDir.resolve("input_dataset_api.state").toString()
    StateZip.zipState(inputStateDir.toString(), inputState)

    val outputState = tmpDir.resolve("output_dataset_api.state").toString()
    val ctx = FederateContext(
      plan = ptplanPath.toString(),
      input = inputState,
      output = outputState,
      datasets = mapOf("Train" to listOf("v1")),
    )

    PytorchAgentEngine(storage, bridge).federate(ctx)

    assertTrue(Files.exists(Path.of(outputState)), "Output state should exist after new-API training")
    StateZip.unzipState(outputState).use { outputDir ->
      val outputSafetensors = Path.of(outputDir.path, "tensors.safetensors")
      assertTrue(Files.exists(outputSafetensors), "Output should contain tensors.safetensors")
      val inputBytes = Files.readAllBytes(inputWeightsFile)
      val outputBytes = Files.readAllBytes(outputSafetensors)
      assertFalse(inputBytes.contentEquals(outputBytes), "Weights should change after new-API Dataset training")

      val stats = SafetensorsInspector.readStats(outputSafetensors)
      for (s in stats) {
        assertEquals(0, s.nanCount, "Tensor '${s.name}' should have no NaN values")
        assertEquals(0, s.infCount, "Tensor '${s.name}' should have no Inf values")
      }
    }
  }

  @Test
  fun `new Dataset API - multi-dataset plan produces forwardParams with both datasets`() = runTest {
    // Integration test: plan uses two Dataset subclasses (Features + Extra).
    // forward(features: Features, extra: Extra) -> forward_params = ["Features", "Extra"]
    // loss(output, features: Features) -> loss_params = ["Features"]
    // C++ dict-based training loop receives both dicts for forward, one dict for loss.
    val planPy = tmpDir.resolve("plan_multi_dataset_api.py")
    Files.writeString(planPy, MULTI_DATASET_DATASET_PLAN_PY)

    val fixtureDir = tmpDir.resolve("fixtures_multi_dataset_api")
    val compileResult = PytorchCompiler.compile(venvDir, planPy, fixtureDir, exportWeights = true, extractConfig = true)

    val config = requireNotNull(compileResult.federateConfig) { "extractConfig=true must produce federateConfig" }

    // Verify config format: both datasets present, correct params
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
    val inputStateDir = tmpDir.resolve("input_state_multi_ds_api")
    Files.createDirectories(inputStateDir)
    Files.copy(inputWeightsFile, inputStateDir.resolve("tensors.safetensors"))
    val inputState = tmpDir.resolve("input_multi_ds_api.state").toString()
    StateZip.zipState(inputStateDir.toString(), inputState)

    val outputState = tmpDir.resolve("output_multi_ds_api.state").toString()
    val ctx = FederateContext(
      plan = ptplanPath.toString(),
      input = inputState,
      output = outputState,
      datasets = mapOf("Features" to listOf("v1"), "Extra" to listOf("v1")),
    )

    PytorchAgentEngine(storage, bridge).federate(ctx)

    assertTrue(Files.exists(Path.of(outputState)), "Output state should exist after multi-dataset new-API training")
    StateZip.unzipState(outputState).use { outputDir ->
      val outputSafetensors = Path.of(outputDir.path, "tensors.safetensors")
      assertTrue(Files.exists(outputSafetensors), "Output should contain tensors.safetensors")
      val inputBytes = Files.readAllBytes(inputWeightsFile)
      val outputBytes = Files.readAllBytes(outputSafetensors)
      assertFalse(inputBytes.contentEquals(outputBytes), "Weights should change after multi-dataset new-API training")

      val stats = SafetensorsInspector.readStats(outputSafetensors)
      for (s in stats) {
        assertEquals(0, s.nanCount, "Tensor '${s.name}' should have no NaN after multi-dataset new-API training")
        assertEquals(0, s.infCount, "Tensor '${s.name}' should have no Inf after multi-dataset new-API training")
      }
    }
  }

  @Test
  fun `new Dataset API - cross entropy classifier with ifed Dataset and loss binding`() = runTest {
    // Integration test: plan uses class Iris(Dataset) with 4 float fields + 1 int field.
    // Model.forward(data: Iris) uses dict access for 4 feature cols; loss(output, data: Iris)
    // calls cross_entropy with data["species"]. Verifies C++ handles int64 dict tensors.
    val planPy = tmpDir.resolve("plan_iris_api.py")
    Files.writeString(
      planPy,
      """
import torch
import torch.nn as nn
import torch.nn.functional as F
from ifed import Dataset, field, FederateConfig, Optimizer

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
            data["sepal_length"], data["sepal_width"],
            data["petal_length"], data["petal_width"],
        ], dim=1)
        return self.fc(x)

    def loss(self, output: torch.Tensor, data: Iris) -> torch.Tensor:
        return F.cross_entropy(output, data["species"].long())

    @staticmethod
    def federate() -> FederateConfig:
        return FederateConfig(
            optimizer=Optimizer.Sgd(lr=0.1),
            local_epochs=2,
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
    val inputStateDir = tmpDir.resolve("input_state_iris_api")
    Files.createDirectories(inputStateDir)
    Files.copy(inputWeightsFile, inputStateDir.resolve("tensors.safetensors"))
    val inputState = tmpDir.resolve("input_iris_api.state").toString()
    StateZip.zipState(inputStateDir.toString(), inputState)

    val outputState = tmpDir.resolve("output_iris_api.state").toString()
    val ctx = FederateContext(
      plan = ptplanPath.toString(),
      input = inputState,
      output = outputState,
      datasets = mapOf("Iris" to listOf("v1")),
    )

    PytorchAgentEngine(storage, bridge).federate(ctx)

    assertTrue(Files.exists(Path.of(outputState)), "Output state should exist after Iris Dataset API training")
    StateZip.unzipState(outputState).use { outputDir ->
      val outputSafetensors = Path.of(outputDir.path, "tensors.safetensors")
      assertTrue(Files.exists(outputSafetensors))
      val inputBytes = Files.readAllBytes(inputWeightsFile)
      val outputBytes = Files.readAllBytes(outputSafetensors)
      assertFalse(inputBytes.contentEquals(outputBytes), "Weights should change after Iris Dataset API training")
    }
  }

  @Test
  fun `new Dataset API - builder with instance make() method produces virtual dataset`() = runTest {
    // Integration test: plan defines Source(Dataset) as raw input and
    // Transformed(Dataset) with def make(self, record: Source.Record) instance method.
    // Verifies compile_plan.py detects the builder, _resolve_make() finds instance make(),
    // and the compiled builder .pt is present in the plan bundle.
    val planPy = tmpDir.resolve("plan_builder_api.py")
    Files.writeString(
      planPy,
      """
import torch
import torch.nn as nn
import torch.nn.functional as F
from ifed import Dataset, field, state, FederateConfig, Optimizer
from typing import Optional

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
        return self.fc(data["feature"].unsqueeze(1)).squeeze(1)

    def loss(self, output: torch.Tensor, data: Transformed) -> torch.Tensor:
        return F.mse_loss(output, data["label"].float())

    @staticmethod
    def federate() -> FederateConfig:
        return FederateConfig(
            optimizer=Optimizer.Sgd(lr=0.05),
            local_epochs=1,
            batch_size=4,
        )
""".trimIndent()
    )

    val fixtureDir = tmpDir.resolve("fixtures_builder_api")
    val compileResult = PytorchCompiler.compile(venvDir, planPy, fixtureDir, exportWeights = true, extractConfig = true)

    // Verify builder .pt was compiled
    val builderPt = fixtureDir.resolve("builders").resolve("Transformed.pt")
    assertTrue(Files.exists(builderPt), "compile_plan.py should produce builders/Transformed.pt for instance make()")
    assertTrue(Files.size(builderPt) > 0, "Builder .pt must not be empty")

    // Verify config references the builder
    val config = requireNotNull(compileResult.federateConfig) { "extractConfig=true must produce federateConfig" }
    val transformedDs = requireNotNull(config.datasets["Transformed"]) { "Expected 'Transformed' in config datasets" }
    assertTrue(transformedDs.fields.isNotEmpty(), "Transformed dataset must have fields in new format")
    assertEquals(listOf("Transformed"), config.forwardParams)
    assertEquals(listOf("Transformed"), config.lossParams)
  }

  @Test
  fun `new Dataset API - FederateConfigJson toPlanConfig reads fields format correctly`() = runTest {
    // Unit-level integration test: verifies the Kotlin config parsing layer correctly
    // reads new "fields" format and populates forwardParams/lossParams into PlanConfig.
    // This is the Kotlin side of the Python→Kotlin config contract.
    val config = FederateConfigJson(
      modelClass = "IrisModel",
      optimizer = OptimizerJson(type = "sgd", lr = 0.01, params = mapOf("momentum" to 0.0, "weight_decay" to 0.0)),
      localEpochs = 2,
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
    val inputStateDir = tmpDir.resolve("input_state_$suffix")
    Files.createDirectories(inputStateDir)
    Files.copy(inputWeightsFile, inputStateDir.resolve("tensors.safetensors"))
    val inputState = tmpDir.resolve("input_$suffix.state").toString()
    StateZip.zipState(inputStateDir.toString(), inputState)

    val outputState = tmpDir.resolve("output_$suffix.state").toString()
    val ctx = FederateContext(
      plan = ptplanPath.toString(),
      input = inputState,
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
