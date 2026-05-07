package org.jetbrains.ifed.tool

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import org.jetbrains.ifed.dataset.common.DatasetYamlSpec
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.nio.file.Path
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class DatasetNameValidationTest {
  companion object {
    private val yamlMapper = ObjectMapper(YAMLFactory()).registerKotlinModule()
  }

  @TempDir
  lateinit var tmpDir: Path

  private fun writeSpec(name: String): DatasetYamlSpec {
    val spec = tmpDir.resolve("spec.yaml").toFile()
    spec.writeText(
      """
      name: $name
      schema:
        x: float32
      values:
        - { x: 1.0 }
      """.trimIndent()
    )
    return yamlMapper.readValue(spec, DatasetYamlSpec::class.java)
  }

  @ParameterizedTest(name = "rejects non-PascalCase name: {0}")
  @ValueSource(strings = ["lowercase", "my_data", "my-data"])
  fun `non-PascalCase dataset names are rejected`(invalidName: String) {
    val store = tmpDir.resolve("store").also { it.toFile().mkdirs() }
    val error = assertFailsWith<IllegalArgumentException> {
      createDataset(writeSpec(invalidName), store)
    }
    assertContains(error.message!!, "PascalCase")
  }

  @Test
  fun `dataset name in PascalCase is accepted`() {
    val store = tmpDir.resolve("store").also { it.toFile().mkdirs() }
    val metadata = createDataset(writeSpec("Iris"), store)
    assertEquals("Iris", metadata.id.name)
  }
}
