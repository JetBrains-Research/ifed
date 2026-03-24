package org.jetbrains.ifed.engine.pytorch.agent

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.common.safetensors.SafetensorsInspector
import org.jetbrains.ifed.dataset.api.DatasetIdentity
import org.jetbrains.ifed.dataset.api.DatasetReader
import org.jetbrains.ifed.dataset.api.DatasetRecord
import org.jetbrains.ifed.dataset.api.DatasetStorageView
import org.jetbrains.ifed.engine.api.agent.FederateContext
import org.jetbrains.ifed.engine.pytorch.common.PytorchAgentPlanBundle
import org.jetbrains.ifed.engine.pytorch.common.PytorchCompiler
import org.jetbrains.ifed.engine.pytorch.common.StateZip
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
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

    val config = mapOf(
      "optimizer" to mapOf(
        "lr" to 0.1,
        "type" to "sgd",
        "params" to mapOf(
          "momentum" to 0.0,
          "weight_decay" to 0.0,
        )
      ),
      "loss" to "mse",
      "local_epochs" to 1,
      "batch_size" to 4,
      "datasets" to mapOf(
        "train" to mapOf(
          "input" to listOf(
            mapOf("name" to "x0", "dtype" to "float32"),
            mapOf("name" to "x1", "dtype" to "float32"),
          ),
          "target" to mapOf("name" to "y", "dtype" to "float32"),
        )
      ),
      "model_class" to "TrivialModel",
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
    val storage = ListDatasetStorageView(mapOf("train:v1" to records))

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
      datasets = mapOf("train" to listOf("v1")),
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
