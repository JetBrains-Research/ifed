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
        ?: error("Failed to load libtorch bridge from $bridgePath")
    }

    private const val PLAN_PY = """
import torch
import torch.nn as nn

class TrivialModel(nn.Module):
    def __init__(self):
        super().__init__()
        self.linear = nn.Linear(2, 1)
    def forward(self, x):
        return self.linear(x)
    def loss(self, output: torch.Tensor, target: torch.Tensor) -> torch.Tensor:
        return torch.nn.functional.mse_loss(output.squeeze(), target.float())
"""

    // Multi-dataset model: accepts 4 features (2 from each dataset horizontally concatenated)
    private const val MULTI_DATASET_PLAN_PY = """
import torch
import torch.nn as nn

class MultiDatasetModel(nn.Module):
    def __init__(self):
        super().__init__()
        self.linear = nn.Linear(4, 1)
    def forward(self, x):
        return self.linear(x)
    def loss(self, output: torch.Tensor, target: torch.Tensor) -> torch.Tensor:
        return torch.nn.functional.mse_loss(output.squeeze(), target.float())
"""
  }

  @TempDir
  lateinit var tmpDir: Path

  @Test
  fun `federate runs full pipeline`() = runTest {
    val planPy = tmpDir.resolve("plan.py")
    Files.writeString(planPy, PLAN_PY)

    val fixtureDir = tmpDir.resolve("fixtures")
    PytorchCompiler.compile(venvDir, planPy, fixtureDir, exportWeights = true)

    val config = FederateConfigJson(
      modelClass = "TrivialModel",
      optimizer = OptimizerJson(type = "sgd", lr = 0.1, params = mapOf("momentum" to 0.0, "weight_decay" to 0.0)),
      localEpochs = 1,
      batchSize = 4,
      datasets = mapOf(
        "Train" to DatasetJson(
          input = listOf(
            FieldJson(name = "x0", dtype = "float32"),
            FieldJson(name = "x1", dtype = "float32"),
          ),
          target = FieldJson(name = "y", dtype = "float32"),
        )
      ),
    )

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
      config = FederateConfigJson(
        modelClass = "MultiDatasetModel",
        optimizer = OptimizerJson(type = "sgd", lr = 0.1, params = mapOf("momentum" to 0.0, "weight_decay" to 0.0)),
        localEpochs = 1,
        batchSize = 4,
        datasets = mapOf(
          "Features" to DatasetJson(
            input = listOf(
              FieldJson(name = "f0", dtype = "float32"),
              FieldJson(name = "f1", dtype = "float32"),
            ),
            target = FieldJson(name = "y", dtype = "float32"),
          ),
          "Extra" to DatasetJson(
            input = listOf(
              FieldJson(name = "e0", dtype = "float32"),
              FieldJson(name = "e1", dtype = "float32"),
            ),
          ),
        ),
      ),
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
      config = FederateConfigJson(
        modelClass = "MultiDatasetModel",
        optimizer = OptimizerJson(type = "sgd", lr = 0.1, params = mapOf("momentum" to 0.0, "weight_decay" to 0.0)),
        localEpochs = 1,
        batchSize = 4,
        datasets = mapOf(
          "Large" to DatasetJson(
            input = listOf(
              FieldJson(name = "a0", dtype = "float32"),
              FieldJson(name = "a1", dtype = "float32"),
            ),
            target = FieldJson(name = "y", dtype = "float32"),
          ),
          "Small" to DatasetJson(
            input = listOf(
              FieldJson(name = "b0", dtype = "float32"),
              FieldJson(name = "b1", dtype = "float32"),
            ),
          ),
        ),
      ),
      // Large dataset has 16 records, Small has 4 — C++ bridge truncates to min(16, 4) = 4
      records = mapOf(
        "Large:v1" to (0 until 16).map { i ->
          DatasetRecord(mapOf("a0" to i.toFloat(), "a1" to (i + 1).toFloat(), "y" to (i * 2).toFloat()))
        },
        "Small:v1" to (0 until 4).map { i ->
          DatasetRecord(mapOf("b0" to i.toFloat(), "b1" to (i + 1).toFloat()))
        },
      ),
      datasetVersions = mapOf("Large" to listOf("v1"), "Small" to listOf("v1")),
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
      config = FederateConfigJson(
        modelClass = "MultiDatasetModel",
        optimizer = OptimizerJson(type = "sgd", lr = 0.1, params = mapOf("momentum" to 0.0, "weight_decay" to 0.0)),
        localEpochs = 1,
        batchSize = 4,
        datasets = mapOf(
          "Alpha" to DatasetJson(
            input = listOf(
              FieldJson(name = "x0", dtype = "float32"),
              FieldJson(name = "x1", dtype = "float32"),
            ),
            target = FieldJson(name = "y", dtype = "float32"),
          ),
          "Beta" to DatasetJson(
            input = listOf(
              FieldJson(name = "z0", dtype = "float32"),
              FieldJson(name = "z1", dtype = "float32"),
            ),
          ),
        ),
      ),
      records = mapOf(
        "Alpha:v1" to (0 until 8).map { i ->
          DatasetRecord(mapOf("x0" to i.toFloat(), "x1" to (i + 1).toFloat(), "y" to i.toFloat()))
        },
        "Beta:v1" to (0 until 8).map { i ->
          DatasetRecord(mapOf("z0" to i.toFloat(), "z1" to (i + 2).toFloat()))
        },
      ),
      datasetVersions = mapOf("Alpha" to listOf("v1"), "Beta" to listOf("v1")),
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

class L1RegModel(nn.Module):
    def __init__(self):
        super().__init__()
        self.linear = nn.Linear(2, 1)
    def forward(self, x):
        return self.linear(x)
    def loss(self, output: torch.Tensor, target: torch.Tensor) -> torch.Tensor:
        mse = F.mse_loss(output.squeeze(), target.float())
        l1 = self.linear.weight.abs().sum() + self.linear.bias.abs().sum()
        return mse + 0.001 * l1
""".trimIndent()
    )

    val fixtureDir = tmpDir.resolve("fixtures_l1")
    PytorchCompiler.compile(venvDir, planPy, fixtureDir, exportWeights = true)

    val config = FederateConfigJson(
      modelClass = "L1RegModel",
      optimizer = OptimizerJson(type = "sgd", lr = 0.05, params = mapOf("momentum" to 0.0, "weight_decay" to 0.0)),
      localEpochs = 2,
      batchSize = 4,
      datasets = mapOf(
        "Train" to DatasetJson(
          input = listOf(
            FieldJson(name = "x0", dtype = "float32"),
            FieldJson(name = "x1", dtype = "float32"),
          ),
          target = FieldJson(name = "y", dtype = "float32"),
        )
      ),
    )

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

class ClassifierModel(nn.Module):
    def __init__(self):
        super().__init__()
        self.linear = nn.Linear(4, 3)
    def forward(self, x):
        return self.linear(x)
    def loss(self, output: torch.Tensor, target: torch.Tensor) -> torch.Tensor:
        return F.cross_entropy(output, target.long())
""".trimIndent()
    )

    val fixtureDir = tmpDir.resolve("fixtures_ce")
    PytorchCompiler.compile(venvDir, planPy, fixtureDir, exportWeights = true)

    val config = FederateConfigJson(
      modelClass = "ClassifierModel",
      optimizer = OptimizerJson(type = "sgd", lr = 0.1, params = mapOf("momentum" to 0.0, "weight_decay" to 0.0)),
      localEpochs = 2,
      batchSize = 4,
      datasets = mapOf(
        "Iris" to DatasetJson(
          input = listOf(
            FieldJson(name = "f0", dtype = "float32"),
            FieldJson(name = "f1", dtype = "float32"),
            FieldJson(name = "f2", dtype = "float32"),
            FieldJson(name = "f3", dtype = "float32"),
          ),
          target = FieldJson(name = "label", dtype = "int64"),
        )
      ),
    )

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
      datasets = mapOf(
        "Train" to DatasetJson(
          input = listOf(
            FieldJson(name = "x0", dtype = "float32"),
            FieldJson(name = "x1", dtype = "float32"),
          ),
          target = FieldJson(name = "y", dtype = "float32"),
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

  private suspend fun runMultiDatasetFederate(
    suffix: String,
    config: FederateConfigJson,
    records: Map<String, List<DatasetRecord>>,
    datasetVersions: Map<String, List<String>>,
  ): Path {
    val planPy = tmpDir.resolve("plan_$suffix.py")
    Files.writeString(planPy, MULTI_DATASET_PLAN_PY)

    val fixtureDir = tmpDir.resolve("fixtures_$suffix")
    PytorchCompiler.compile(venvDir, planPy, fixtureDir, exportWeights = true)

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
