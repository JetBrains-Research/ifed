package org.jetbrains.ifed.engine.pytorch.common

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

// Proves REAL compiler output flows through the REAL agent reader end-to-end (JVM boundary only, no native lane).
class ConfigContractIntegrationTest {

  private fun canonConfigPath(): Path =
    repoRoot().resolve("engine/pytorch/python/compiler/tests/fixtures/canon_config.json")

  // Richer than canon_config.json (vector shape + categorical dtype); a committed conformance fixture, not hand-fabricated here.
  private fun evaluateBlockConfigPath(): Path =
    repoRoot().resolve("engine/pytorch/contract/conformance/valid_evaluate_block.json")

  @Test
  fun `real compiler output passes the validate gate and reads into the expected schema`(@TempDir tempDir: Path) {
    val modelPt = tempDir.resolve("model.pt").also { it.writeText("stub") }
    val bundle = PytorchAgentPlanBundle(modelPt, canonConfigPath())
    bundle.validate() // must not throw: forward-compat guarantee for real producer output

    // .config is the exact call path PytorchAgentEngine.federate uses
    val config = bundle.config
    assertEquals("IrisModel", config.modelClass)

    val fields = config.datasetSchemas()["Iris"]!!
    assertEquals(5, fields.size)
    for (name in listOf("sepal_length", "sepal_width", "petal_length", "petal_width")) {
      assertEquals(DataType.FLOAT32, fields[name]!!.dtype)
      assertEquals(1, fields[name]!!.elementsPerRecord)
      assertFalse(fields[name]!!.categorical)
    }
    assertEquals(DataType.INT64, fields["species"]!!.dtype)
    assertEquals(1, fields["species"]!!.elementsPerRecord)
  }

  @Test
  fun `real fixture with vector and categorical fields maps element counts correctly`(@TempDir tempDir: Path) {
    // canon_config.json only carries scalar fields; this committed fixture supplies the shape+categorical case.
    val modelPt = tempDir.resolve("model.pt").also { it.writeText("stub") }
    val fields = PytorchAgentPlanBundle(modelPt, evaluateBlockConfigPath()).config.datasetSchemas()["Iris"]!!

    assertEquals(DataType.FLOAT32, fields["sepal_length"]!!.dtype)
    assertEquals(1, fields["sepal_length"]!!.elementsPerRecord)

    assertEquals(DataType.FLOAT32, fields["embedding"]!!.dtype)
    assertEquals(128, fields["embedding"]!!.elementsPerRecord)

    assertEquals(DataType.INT64, fields["species"]!!.dtype)
    assertEquals(1, fields["species"]!!.elementsPerRecord)
    assertTrue(fields["species"]!!.categorical)
  }

  @Test
  fun `agent reads the producer's config bytes verbatim through save and load`(@TempDir tempDir: Path) = runTest {
    val modelPt = tempDir.resolve("model.pt").also { it.writeText("stub") }
    val originalBytes = Files.readAllBytes(canonConfigPath())

    val bundle = PytorchAgentPlanBundle(modelPt, canonConfigPath())
    val zipPath = tempDir.resolve("agent_plan.pt")
    bundle.save(zipPath)

    PytorchAgentPlanBundle.load(zipPath).use { loaded ->
      val readBytes = Files.readAllBytes(loaded.configJsonPath)
      assertContentEquals(originalBytes, readBytes)
    }
  }

  // Declaration-order preservation (>1 dataset) is only exercised inline in test_config_contract.py, not asserted here.
}
