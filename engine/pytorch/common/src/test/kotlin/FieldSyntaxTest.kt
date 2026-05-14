package org.jetbrains.ifed.engine.pytorch.common

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class FieldSyntaxTest {

  companion object {
    val venvDir: Path = Path.of(
      System.getProperty("pytorch.test.venv")
        ?: error("pytorch.test.venv system property not set — run tests via ./gradlew :engine:pytorch:common:test")
    )

    val python: String get() = venvDir.resolve("bin/python").toString()

    private val PLAN_NEW_SYNTAX = """
import torch
import torch.nn as nn
from typing import Dict, NamedTuple
from ifed import Dataset, Float, Int, Bool, FederateConfig, Flow, Optimizer, load_params, dump_params

class AgentState(NamedTuple):
    params: Dict[str, torch.Tensor]

class Sample(Dataset):
    x = Float
    count = Int
    flag = Bool
    embedding = Float[4]

class Model(nn.Module):
    def __init__(self):
        super().__init__()
        self.fc = nn.Linear(4, 2)

    def forward(self, data: Sample) -> torch.Tensor:
        return self.fc(data.embedding)

    def loss(self, output: torch.Tensor, data: Sample) -> torch.Tensor:
        return torch.nn.functional.cross_entropy(output, data.count.long())

    def load(self, state: AgentState) -> None:
        load_params(self, state.params)

    def dump(self) -> AgentState:
        return AgentState(params=dump_params(self))

    @staticmethod
    def federate() -> FederateConfig:
        return FederateConfig(flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.01), local_epochs=1), batch_size=16)
""".trimIndent()

  }

  @Test
  fun `new ifed dot Float Int Bool and sized field syntax compiles to model pt and config`(
    @TempDir planDir: Path,
    @TempDir outputDir: Path,
  ) {
    planDir.resolve("plan.py").writeText(PLAN_NEW_SYNTAX)

    val result = PytorchCompiler.compile(
      venvDir = venvDir,
      planPy = planDir.resolve("plan.py"),
      outputDir = outputDir,
      exportWeights = false,
      extractConfig = true,
    )

    assertTrue(result.modelPt.toFile().exists(), "model.pt must exist")
    assertTrue(result.modelPt.toFile().length() > 100, "model.pt must be non-trivial")
    assertNotNull(result.federateConfig, "config must be extracted")
    val config = result.federateConfig!!
    val ds = config.datasets["Sample"]
    assertNotNull(ds, "Sample dataset must be in config")
  }

  @Test
  fun `sized field ifed dot Float 4 produces dims in config`(
    @TempDir planDir: Path,
    @TempDir outputDir: Path,
  ) {
    planDir.resolve("plan.py").writeText(PLAN_NEW_SYNTAX)

    val result = PytorchCompiler.compile(
      venvDir = venvDir,
      planPy = planDir.resolve("plan.py"),
      outputDir = outputDir,
      exportWeights = false,
      extractConfig = true,
    )

    val config = result.federateConfig!!
    val fields = config.datasets["Sample"]!!.fields
    val embeddingField = fields.firstOrNull { it.name == "embedding" }
    assertNotNull(embeddingField, "embedding field must be present")
    assertEquals(listOf(4), embeddingField.dims, "embedding must have dims=[4]")
  }
}
