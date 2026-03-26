package org.jetbrains.ifed.tool

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.assertContains
import kotlin.test.assertFailsWith

class DatasetNameValidationTest {

  @TempDir
  lateinit var tmpDir: Path

  @Test
  fun `dataset name must start with uppercase letter`() {
    val store = tmpDir.resolve("store").also { it.toFile().mkdirs() }
    val spec = tmpDir.resolve("spec.yaml").toFile()

    spec.writeText("""
      name: lowercase
      schema:
        x: float32
      values:
        - { x: 1.0 }
    """.trimIndent())

    val error = assertFailsWith<IllegalArgumentException> {
      createDataset(
        com.fasterxml.jackson.databind.ObjectMapper(com.fasterxml.jackson.dataformat.yaml.YAMLFactory())
          .registerModule(com.fasterxml.jackson.module.kotlin.KotlinModule.Builder().build())
          .readValue(spec, org.jetbrains.ifed.dataset.common.DatasetYamlSpec::class.java),
        store,
      )
    }
    assertContains(error.message!!, "must match")
  }

  @Test
  fun `dataset name in PascalCase is accepted`() {
    val store = tmpDir.resolve("store").also { it.toFile().mkdirs() }
    val spec = tmpDir.resolve("spec.yaml").toFile()

    spec.writeText("""
      name: Iris
      schema:
        x: float32
      values:
        - { x: 1.0 }
    """.trimIndent())

    val metadata = createDataset(
      com.fasterxml.jackson.databind.ObjectMapper(com.fasterxml.jackson.dataformat.yaml.YAMLFactory())
        .registerModule(com.fasterxml.jackson.module.kotlin.KotlinModule.Builder().build())
        .readValue(spec, org.jetbrains.ifed.dataset.common.DatasetYamlSpec::class.java),
      store,
    )
    kotlin.test.assertEquals("Iris", metadata.id.name)
  }

  @Test
  fun `dataset name with underscore is rejected`() {
    val store = tmpDir.resolve("store").also { it.toFile().mkdirs() }
    val spec = tmpDir.resolve("spec.yaml").toFile()

    spec.writeText("""
      name: my_data
      schema:
        x: float32
      values:
        - { x: 1.0 }
    """.trimIndent())

    val error = assertFailsWith<IllegalArgumentException> {
      createDataset(
        com.fasterxml.jackson.databind.ObjectMapper(com.fasterxml.jackson.dataformat.yaml.YAMLFactory())
          .registerModule(com.fasterxml.jackson.module.kotlin.KotlinModule.Builder().build())
          .readValue(spec, org.jetbrains.ifed.dataset.common.DatasetYamlSpec::class.java),
        store,
      )
    }
    assertContains(error.message!!, "must match")
  }

  @Test
  fun `dataset name with hyphen is rejected`() {
    val store = tmpDir.resolve("store").also { it.toFile().mkdirs() }
    val spec = tmpDir.resolve("spec.yaml").toFile()

    spec.writeText("""
      name: my-data
      schema:
        x: float32
      values:
        - { x: 1.0 }
    """.trimIndent())

    val error = assertFailsWith<IllegalArgumentException> {
      createDataset(
        com.fasterxml.jackson.databind.ObjectMapper(com.fasterxml.jackson.dataformat.yaml.YAMLFactory())
          .registerModule(com.fasterxml.jackson.module.kotlin.KotlinModule.Builder().build())
          .readValue(spec, org.jetbrains.ifed.dataset.common.DatasetYamlSpec::class.java),
        store,
      )
    }
    assertContains(error.message!!, "must match")
  }
}
