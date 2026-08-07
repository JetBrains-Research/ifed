package org.jetbrains.ifed.engine.pytorch.common

import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PythonErrorExtractionTest {

  @Test
  fun `picks the exception line out of a traceback`() {
    val stderr = """
      Traceback (most recent call last):
        File "/plans/plan.py", line 71, in init
          raise ValueError('seed data missing')
      ValueError: seed data missing
    """.trimIndent()
    assertEquals("ValueError: seed data missing", PytorchCompiler.pythonError(stderr))
  }

  @Test
  fun `keeps a multi-line exception message intact`() {
    val stderr = """
      Traceback (most recent call last):
        File "/plans/plan.py", line 12, in <module>
      RuntimeError: forward() failed:
        expected shape [4, 2]
        got shape [4, 3]
    """.trimIndent()
    val msg = PytorchCompiler.pythonError(stderr)
    assertTrue(msg.startsWith("RuntimeError: forward() failed:"), "should start at the header; got: $msg")
    assertTrue(msg.contains("got shape [4, 3]"), "should keep continuation lines; got: $msg")
  }

  @Test
  fun `takes the final exception of a chained traceback`() {
    val stderr = """
      Traceback (most recent call last):
      KeyError: 'sepal_length'

      During handling of the above exception, another exception occurred:

      Traceback (most recent call last):
      ValueError: dataset Iris has no field 'sepal_length'
    """.trimIndent()
    assertEquals(
      "ValueError: dataset Iris has no field 'sepal_length'",
      PytorchCompiler.pythonError(stderr),
    )
  }

  @Test
  fun `falls back to the last non-blank line when nothing looks like an exception`() {
    assertEquals("something went sideways", PytorchCompiler.pythonError("noise\nsomething went sideways\n\n"))
  }

  @Test
  fun `reports unknown error for empty stderr`() {
    assertEquals("unknown error", PytorchCompiler.pythonError("   \n\n"))
  }

  @Test
  fun `does not mistake a progress line for an exception`() {
    val stderr = "Output config path: /tmp/out/agent/config.json"
    assertEquals("Output config path: /tmp/out/agent/config.json", PytorchCompiler.pythonError(stderr))
  }
}

@Tag("pytorch")
class PytorchCompilerErrorTest {

  companion object {
    val venvDir: Path = Path.of(
      System.getProperty("pytorch.test.venv")
        ?: error("pytorch.test.venv system property not set — run tests via ./gradlew :engine:pytorch:common:test")
    )
  }

  @TempDir
  lateinit var tmpDir: Path

  // init() runs after the compiler prints its progress lines, so a naive scrape of the merged
  // stream reports "Output config path: ..." instead of the real error.
  @Test
  fun `failure after progress output reports the exception, not a progress line`() {
    val planDir = tmpDir.resolve("plan")
    planDir.toFile().mkdirs()
    planDir.resolve("plan.py").writeText(
      """
import torch
import torch.nn as nn
import torch.nn.functional as F
from typing import Dict, NamedTuple, Optional
from ifed import Dataset, Float, FederatedModel, Flow, Optimizer, load_params, dump_params

class AgentState(NamedTuple):
    params: Optional[Dict[str, torch.Tensor]]

class Tiny(Dataset):
    x = Float()
    y = Float()

class InitFailsModel(FederatedModel):
    def __init__(self):
        super().__init__(
            flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.01), local_epochs=1),
            batch_size=1,
        )
        self.fc = nn.Linear(1, 1)

    def source(self, tiny: Tiny) -> Dict[str, torch.Tensor]:
        return tiny.tensors()

    def forward(self, data: Dict[str, torch.Tensor]) -> torch.Tensor:
        return self.fc(data['x'].unsqueeze(-1))

    def loss(self, output: torch.Tensor, data: Dict[str, torch.Tensor]) -> torch.Tensor:
        return F.mse_loss(output.squeeze(), data['y'])

    def load(self, state: AgentState) -> None:
        load_params(self, state.params)

    def dump(self) -> AgentState:
        return AgentState(params=dump_params(self))

def init(dir):
    raise ValueError('seed data missing: expected train.csv')
      """.trimIndent()
    )

    val ex = assertThrows<IllegalStateException> {
      PytorchCompiler.compile(venvDir, planDir, tmpDir.resolve("out"))
    }
    val msg = ex.message ?: ""
    assertTrue(
      msg.contains("seed data missing: expected train.csv"),
      "Should surface the plan's own error; got: $msg",
    )
    assertFalse(
      msg.contains("Output config path") || msg.contains("Output model path"),
      "Should not report a stdout progress line as the error; got: $msg",
    )
  }
}
