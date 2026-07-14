package org.jetbrains.ifed.engine.pytorch.common

import org.jetbrains.ifed.common.serialize.jsonMapper
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.assertFailsWith

// Proves validate() actually loads the bundled schema and networknt parses 2020-12 if/then/anyOf/$ref, ignoring x-ifed-*.
class ConfigValidateTest {

  private fun bundle(tempDir: Path, json: String): PytorchAgentPlanBundle {
    val modelPt = tempDir.resolve("model.pt").also { it.writeText("stub") }
    val configJson = tempDir.resolve("config.json").also { it.writeText(json) }
    return PytorchAgentPlanBundle(modelPt, configJson)
  }

  // --- VERSION GATE ---

  @Test
  fun `validate rejects contract_major mismatch`(@TempDir tempDir: Path) {
    // schema const and the explicit ContractVersion.MAJOR check both derive from VERSION, so a mismatch always fails.
    assertFailsWith<InvalidPytorchConfig> {
      bundle(
        tempDir,
        """
        { "contract_major": 2, "flow": { "kind": "collect" }, "batch_size": 8, "datasets": {} }
        """.trimIndent(),
      ).validate()
    }
  }

  // --- Cross-impl parity corpus: same files + manifest the Python jsonschema test consumes ---

  @Test
  fun `validate agrees with the shared conformance corpus manifest`(@TempDir tempDir: Path) {
    val corpusDir = repoRoot().resolve("engine/pytorch/contract/conformance")
    val manifest = jsonMapper().readTree(corpusDir.resolve("manifest.json").toFile())
    val fields = manifest.fields()
    while (fields.hasNext()) {
      val entry = fields.next()
      val fileName = entry.key
      val expected = entry.value.asText()
      val json = Files.readString(corpusDir.resolve(fileName))
      when (expected) {
        "accept" -> bundle(tempDir, json).validate()
        "reject" -> assertFailsWith<InvalidPytorchConfig> { bundle(tempDir, json).validate() }
        else -> error("manifest.json: unknown verdict '$expected' for $fileName")
      }
    }
  }
}
