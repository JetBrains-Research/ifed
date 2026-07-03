package org.jetbrains.ifed.engine.pytorch.agent

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.dataset.api.DatasetIdentity
import org.jetbrains.ifed.dataset.api.DatasetReader
import org.jetbrains.ifed.dataset.api.DatasetRecord
import org.jetbrains.ifed.dataset.api.DatasetStorageView
import org.jetbrains.ifed.engine.api.agent.FederateContext
import org.jetbrains.ifed.engine.pytorch.common.PytorchAgentPlanBundle
import org.jetbrains.ifed.engine.pytorch.common.PytorchCompiler
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@Tag("pytorch")
class RLAgentEngineTest {
  companion object {
    val venvDir: Path = Path.of(requireNotNull(System.getProperty("pytorch.test.venv")))

    val bridge: LibtorchBridge by lazy {
      val bridgePath = Path.of(requireNotNull(System.getProperty("pytorch.agent.bridge.path")))
      runBlocking { LibtorchBridge.create(bridgePath) }
    }

    private const val FROZEN_REF_PLAN_PY = """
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

class FrozenRefModel(FederatedModel):
    def __init__(self):
        super().__init__(
            flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.1), local_epochs=1),
            batch_size=4,
        )
        self.policy = nn.Linear(2, 1)
        self.ref_model = nn.Linear(2, 1)
        self.ref_model.requires_grad_(False)

    def source(self, train: Train) -> Dict[str, torch.Tensor]:
        return train.tensors()

    def forward(self, data: Dict[str, torch.Tensor]) -> torch.Tensor:
        x = torch.stack([data['x0'], data['x1']], dim=1)
        return self.policy(x)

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
  fun `frozen ref_model params excluded from output safetensors`() = runTest {
    val planPy = tmpDir.resolve("plan_frozen_ref.py")
    Files.writeString(planPy, FROZEN_REF_PLAN_PY)

    val fixtureDir = tmpDir.resolve("fixtures_frozen_ref")
    val compileResult = PytorchCompiler.compile(venvDir, planPy, fixtureDir)

    val ptplanPath = tmpDir.resolve("plan_frozen_ref.ptplan")
    PytorchAgentPlanBundle(compileResult.modelPt, compileResult.configJson).save(ptplanPath)

    val records = (0 until 8).map { i ->
      DatasetRecord(
        mapOf(
          "x0" to i.toFloat(),
          "x1" to (i + 1).toFloat(),
          "y" to (i * 2).toFloat(),
        )
      )
    }
    val storage = RLListDatasetStorageView(mapOf("Train:v1" to records))

    val inputState = requireNotNull(compileResult.initState) { "Test plan must produce init_state.pt" }

    val outputState = tmpDir.resolve("output_frozen_ref.state").toString()
    val ctx = FederateContext(
      plan = ptplanPath.toString(),
      input = inputState.toString(),
      output = outputState,
      datasets = mapOf("Train" to listOf("v1")),
      taskId = "",
    )

    PytorchAgentEngine(storage, bridge).federate(ctx)

    assertTrue(Files.exists(Path.of(outputState)), "Output state should exist after frozen-ref training")
    val outStats = StateArchiveTestUtil.readStateArchive(venvDir, Path.of(outputState), tmpDir)
    val outputNames = outStats.tensorNames.toSet()

    assertTrue(
      outputNames.any { it.startsWith("policy.") },
      "Output state must contain 'policy.*' tensors; got: $outputNames",
    )
    assertFalse(
      outputNames.any { it.startsWith("ref_model.") },
      "Output state must NOT contain 'ref_model.*' tensors (frozen); got: $outputNames",
    )
  }
}

private class RLListDatasetStorageView(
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
