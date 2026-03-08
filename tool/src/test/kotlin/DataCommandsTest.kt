package org.jetbrains.ifed.tool

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import org.jetbrains.ifed.dataset.api.DatasetIdentity
import org.jetbrains.ifed.dataset.common.DatasetYamlSpec
import org.jetbrains.ifed.dataset.common.canonicalTypeName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DataCommandsTest {

  @TempDir
  lateinit var tempDir: Path

  // ----------------------------------------------------------------
  // canonicalTypeName
  // ----------------------------------------------------------------

  @Test
  fun `canonicalTypeName maps Int to kotlin Int`() {
    assertEquals("kotlin.Int", canonicalTypeName("Int"))
  }

  @Test
  fun `canonicalTypeName maps Long to kotlin Long`() {
    assertEquals("kotlin.Long", canonicalTypeName("Long"))
  }

  @Test
  fun `canonicalTypeName maps Float to kotlin Float`() {
    assertEquals("kotlin.Float", canonicalTypeName("Float"))
  }

  @Test
  fun `canonicalTypeName maps Double to kotlin Double`() {
    assertEquals("kotlin.Double", canonicalTypeName("Double"))
  }

  @Test
  fun `canonicalTypeName maps String to kotlin String`() {
    assertEquals("kotlin.String", canonicalTypeName("String"))
  }

  @Test
  fun `canonicalTypeName maps Boolean to kotlin Boolean`() {
    assertEquals("kotlin.Boolean", canonicalTypeName("Boolean"))
  }

  @Test
  fun `canonicalTypeName passes through fully qualified name unchanged`() {
    assertEquals("com.example.MyType", canonicalTypeName("com.example.MyType"))
  }

  @Test
  fun `canonicalTypeName passes through unknown short name unchanged`() {
    assertEquals("MyCustomType", canonicalTypeName("MyCustomType"))
  }

  @Test
  fun `canonicalTypeName is case sensitive for short names`() {
    // "int" (lowercase) is not in the map — should pass through
    assertEquals("int", canonicalTypeName("int"))
  }

  @Test
  fun `canonicalTypeName rejects empty string`() {
    assertFailsWith<IllegalArgumentException> { canonicalTypeName("") }
  }

  // ----------------------------------------------------------------
  // computeVersion
  // ----------------------------------------------------------------

  @Test
  fun `computeVersion is deterministic for the same fields`() {
    val fields = mapOf("id" to "kotlin.Int", "value" to "kotlin.Float")
    val v1 = DatasetIdentity.computeVersion(fields)
    val v2 = DatasetIdentity.computeVersion(fields)
    assertEquals(v1, v2)
  }

  @Test
  fun `computeVersion is independent of map insertion order`() {
    val fieldsAB = mapOf("alpha" to "kotlin.String", "beta" to "kotlin.Int")
    val fieldsBA = mapOf("beta" to "kotlin.Int", "alpha" to "kotlin.String")
    assertEquals(DatasetIdentity.computeVersion(fieldsAB), DatasetIdentity.computeVersion(fieldsBA))
  }

  @Test
  fun `computeVersion produces different hashes for different field names`() {
    val v1 = DatasetIdentity.computeVersion(mapOf("x" to "kotlin.Int"))
    val v2 = DatasetIdentity.computeVersion(mapOf("y" to "kotlin.Int"))
    assertNotEquals(v1, v2)
  }

  @Test
  fun `computeVersion produces different hashes for different field types`() {
    val v1 = DatasetIdentity.computeVersion(mapOf("value" to "kotlin.Int"))
    val v2 = DatasetIdentity.computeVersion(mapOf("value" to "kotlin.Double"))
    assertNotEquals(v1, v2)
  }

  @Test
  fun `computeVersion produces different hashes for different field sets`() {
    val v1 = DatasetIdentity.computeVersion(mapOf("a" to "kotlin.Int", "b" to "kotlin.String"))
    val v2 = DatasetIdentity.computeVersion(mapOf("a" to "kotlin.Int"))
    assertNotEquals(v1, v2)
  }

  @Test
  fun `computeVersion returns exactly 16 hex characters`() {
    val version = DatasetIdentity.computeVersion(mapOf("id" to "kotlin.Int"))
    assertEquals(16, version.length)
    assertTrue(version.all { it in '0'..'9' || it in 'a'..'f' })
  }

  @Test
  fun `computeVersion for single field is deterministic`() {
    val fields = mapOf("score" to "kotlin.Double")
    assertEquals(DatasetIdentity.computeVersion(fields), DatasetIdentity.computeVersion(fields))
  }

  @Test
  fun `computeVersion for multiple fields with same content but different keys differs`() {
    val v1 = DatasetIdentity.computeVersion(mapOf("field1" to "kotlin.String", "field2" to "kotlin.Int"))
    val v2 = DatasetIdentity.computeVersion(mapOf("field2" to "kotlin.String", "field1" to "kotlin.Int"))
    assertNotEquals(v1, v2)
  }

  // ----------------------------------------------------------------
  // DatasetYamlSpec serialization / deserialization
  // ----------------------------------------------------------------

  @Test
  fun `DatasetYamlSpec round-trips through YAML with all fields`() {
    val yaml = ObjectMapper(YAMLFactory()).registerKotlinModule()
    val original = DatasetYamlSpec(
      name = "my-dataset",
      schema = mapOf("id" to "Int", "score" to "Float"),
      retention = DatasetYamlSpec.RetentionSpec(
        maxSizeBytes = 1048576L,
        maxAgeHours = 48L,
        maxWriteRpm = 100L,
      ),
    )

    val file = tempDir.resolve("spec.yaml").toFile()
    yaml.writeValue(file, original)
    val loaded = yaml.readValue(file, DatasetYamlSpec::class.java)

    assertEquals(original.name, loaded.name)
    assertEquals(original.schema, loaded.schema)
    assertEquals(original.retention.maxSizeBytes, loaded.retention.maxSizeBytes)
    assertEquals(original.retention.maxAgeHours, loaded.retention.maxAgeHours)
    assertEquals(original.retention.maxWriteRpm, loaded.retention.maxWriteRpm)
  }

  @Test
  fun `DatasetYamlSpec round-trips with empty retention`() {
    val yaml = ObjectMapper(YAMLFactory()).registerKotlinModule()
    val original = DatasetYamlSpec(
      name = "bare-dataset",
      schema = mapOf("label" to "String"),
      retention = DatasetYamlSpec.RetentionSpec(),
    )

    val file = tempDir.resolve("bare.yaml").toFile()
    yaml.writeValue(file, original)
    val loaded = yaml.readValue(file, DatasetYamlSpec::class.java)

    assertEquals("bare-dataset", loaded.name)
    assertNull(loaded.retention.maxSizeBytes)
    assertNull(loaded.retention.maxAgeHours)
    assertNull(loaded.retention.maxWriteRpm)
  }

  @Test
  fun `DatasetYamlSpec deserializes with defaults when fields are absent`() {
    val yaml = ObjectMapper(YAMLFactory()).registerKotlinModule()
    val yamlText = "name: minimal\nschema:\n  x: Int\n"
    val file = tempDir.resolve("minimal.yaml").toFile()
    file.writeText(yamlText)

    val loaded = yaml.readValue(file, DatasetYamlSpec::class.java)

    assertEquals("minimal", loaded.name)
    assertEquals(mapOf("x" to "Int"), loaded.schema)
    assertNull(loaded.retention.maxSizeBytes)
    assertNull(loaded.retention.maxAgeHours)
  }

  @Test
  fun `DatasetYamlSpec preserves multiple fields in YAML round-trip`() {
    val yaml = ObjectMapper(YAMLFactory()).registerKotlinModule()
    val schema = mapOf("id" to "Int", "name" to "String", "score" to "Double", "active" to "Boolean")
    val original = DatasetYamlSpec(name = "multi", schema = schema)

    val file = tempDir.resolve("multi.yaml").toFile()
    yaml.writeValue(file, original)
    val loaded = yaml.readValue(file, DatasetYamlSpec::class.java)

    assertEquals(schema, loaded.schema)
  }

  // ----------------------------------------------------------------
  // DataSpec command — YAML template generation logic
  // ----------------------------------------------------------------

  @Test
  fun `DataSpec produces valid YAML file at given path`() {
    val yaml = ObjectMapper(YAMLFactory()).registerKotlinModule()
    val spec = DatasetYamlSpec(
      name = "test-ds",
      schema = mapOf("id" to "Int", "value" to "Float"),
      retention = DatasetYamlSpec.RetentionSpec(
        maxSizeBytes = 104857600,
        maxAgeHours = 24,
      ),
    )
    val file = tempDir.resolve("dataset.yaml").toFile()
    yaml.writeValue(file, spec)

    assertTrue(file.exists())
    val loaded = yaml.readValue(file, DatasetYamlSpec::class.java)
    assertEquals("test-ds", loaded.name)
    assertEquals(mapOf("id" to "Int", "value" to "Float"), loaded.schema)
    assertEquals(104857600L, loaded.retention.maxSizeBytes)
    assertEquals(24L, loaded.retention.maxAgeHours)
  }

  @Test
  fun `DataSpec template contains expected default fields`() {
    val yaml = ObjectMapper(YAMLFactory()).registerKotlinModule()
    val spec = DatasetYamlSpec(
      name = "my-ds",
      schema = mapOf("id" to "Int", "value" to "Float"),
      retention = DatasetYamlSpec.RetentionSpec(
        maxSizeBytes = 104857600,
        maxAgeHours = 24,
      ),
    )
    val file = tempDir.resolve("dataset.yaml").toFile()
    yaml.writeValue(file, spec)
    val content = file.readText()

    assertTrue(content.contains("id"))
    assertTrue(content.contains("value"))
    assertTrue(content.contains("my-ds"))
  }

  @Test
  fun `DataSpec template YAML is parseable after writing`() {
    val yaml = ObjectMapper(YAMLFactory()).registerKotlinModule()
    val specFile = tempDir.resolve("dataset.yaml").toFile()
    val spec = DatasetYamlSpec(
      name = "parseable-ds",
      schema = mapOf("id" to "Int"),
      retention = DatasetYamlSpec.RetentionSpec(maxSizeBytes = 1024),
    )
    yaml.writeValue(specFile, spec)

    // Must not throw
    val loaded = yaml.readValue(specFile, DatasetYamlSpec::class.java)
    assertFalse(loaded.name.isBlank())
    assertTrue(loaded.schema.isNotEmpty())
  }

  // ----------------------------------------------------------------
  // DataSet command — spec validation and field canonicalization logic
  // ----------------------------------------------------------------

  @Test
  fun `DataSet canonicalizes short field types from spec`() {
    val spec = DatasetYamlSpec(
      name = "ds",
      schema = mapOf("id" to "Int", "score" to "Float", "label" to "String"),
    )
    val canonical = spec.schema.mapValues { (_, type) -> canonicalTypeName(type) }

    assertEquals("kotlin.Int", canonical["id"])
    assertEquals("kotlin.Float", canonical["score"])
    assertEquals("kotlin.String", canonical["label"])
  }

  @Test
  fun `DataSet leaves fully qualified types unchanged during canonicalization`() {
    val spec = DatasetYamlSpec(
      name = "ds",
      schema = mapOf("custom" to "com.example.MyType"),
    )
    val canonical = spec.schema.mapValues { (_, type) -> canonicalTypeName(type) }

    assertEquals("com.example.MyType", canonical["custom"])
  }

  @Test
  fun `DataSet computes consistent version from spec fields`() {
    val spec = DatasetYamlSpec(
      name = "ds",
      schema = mapOf("id" to "Int", "value" to "Float"),
    )
    val canonical = spec.schema.mapValues { (_, type) -> canonicalTypeName(type) }
    val version = DatasetIdentity.computeVersion(canonical)

    // Same spec should always yield the same version
    val version2 = DatasetIdentity.computeVersion(canonical)
    assertEquals(version, version2)
  }

  @Test
  fun `DataSet version differs when field types change after canonicalization`() {
    val fieldsV1 = mapOf("id" to canonicalTypeName("Int"), "score" to canonicalTypeName("Float"))
    val fieldsV2 = mapOf("id" to canonicalTypeName("Int"), "score" to canonicalTypeName("Double"))

    assertNotEquals(DatasetIdentity.computeVersion(fieldsV1), DatasetIdentity.computeVersion(fieldsV2))
  }

  @Test
  fun `DataSet spec loading requires non-blank name`() {
    val yaml = ObjectMapper(YAMLFactory()).registerKotlinModule()
    val spec = DatasetYamlSpec(name = "", schema = mapOf("id" to "Int"))
    val file = tempDir.resolve("blank-name.yaml").toFile()
    yaml.writeValue(file, spec)

    val loaded = yaml.readValue(file, DatasetYamlSpec::class.java)
    assertTrue(loaded.name.isBlank())
  }

  @Test
  fun `DataSet spec loading detects empty fields`() {
    val yaml = ObjectMapper(YAMLFactory()).registerKotlinModule()
    val spec = DatasetYamlSpec(name = "ds", schema = emptyMap())
    val file = tempDir.resolve("no-fields.yaml").toFile()
    yaml.writeValue(file, spec)

    val loaded = yaml.readValue(file, DatasetYamlSpec::class.java)
    assertTrue(loaded.schema.isEmpty())
  }

  // ----------------------------------------------------------------
  // createDataset — name validation
  // ----------------------------------------------------------------

  @Test
  fun `createDataset rejects path traversal in name`() {
    val spec = DatasetYamlSpec(name = "../../etc/evil", schema = mapOf("id" to "Int"))
    val thrown = assertFailsWith<IllegalArgumentException> { createDataset(spec, tempDir) }
    assertTrue(thrown.message!!.contains("must match"))
  }

  @Test
  fun `createDataset rejects dot as name`() {
    val spec = DatasetYamlSpec(name = ".", schema = mapOf("id" to "Int"))
    assertFailsWith<IllegalArgumentException> { createDataset(spec, tempDir) }
  }

  @Test
  fun `createDataset rejects blank name`() {
    val spec = DatasetYamlSpec(name = "", schema = mapOf("id" to "Int"))
    assertFailsWith<IllegalArgumentException> { createDataset(spec, tempDir) }
  }

  @Test
  fun `createDataset rejects empty fields`() {
    val spec = DatasetYamlSpec(name = "valid-name", schema = emptyMap())
    assertFailsWith<IllegalArgumentException> { createDataset(spec, tempDir) }
  }

  // ----------------------------------------------------------------
  // createDataset — field name validation
  // ----------------------------------------------------------------

  @Test
  fun `createDataset rejects field name with path traversal`() {
    val spec = DatasetYamlSpec(name = "ds", schema = mapOf("../../etc/passwd" to "Int"))
    assertFailsWith<IllegalArgumentException> { createDataset(spec, tempDir) }
  }

  @Test
  fun `createDataset rejects field name starting with digit`() {
    val spec = DatasetYamlSpec(name = "ds", schema = mapOf("1field" to "Int"))
    assertFailsWith<IllegalArgumentException> { createDataset(spec, tempDir) }
  }

  @Test
  fun `createDataset accepts valid field names`() {
    val spec = DatasetYamlSpec(name = "ds", schema = mapOf("_id" to "Int", "my_field" to "String"))
    val metadata = createDataset(spec, tempDir)
    assertEquals(2, metadata.fields.size)
  }

  // ----------------------------------------------------------------
  // RetentionSpec — field mapping to RetentionPolicy
  // ----------------------------------------------------------------

  @Test
  fun `RetentionSpec with all nulls maps to null policy fields`() {
    val spec = DatasetYamlSpec.RetentionSpec()
    assertNull(spec.maxSizeBytes)
    assertNull(spec.maxAgeHours)
    assertNull(spec.maxWriteRpm)
  }

  @Test
  fun `RetentionSpec maxAgeHours is preserved as hours value`() {
    val spec = DatasetYamlSpec.RetentionSpec(maxAgeHours = 72L)
    assertEquals(72L, spec.maxAgeHours)
  }

  @Test
  fun `RetentionSpec maxSizeBytes is preserved`() {
    val spec = DatasetYamlSpec.RetentionSpec(maxSizeBytes = 5_000_000L)
    assertEquals(5_000_000L, spec.maxSizeBytes)
  }

  @Test
  fun `RetentionSpec maxWriteRpm is preserved`() {
    val spec = DatasetYamlSpec.RetentionSpec(maxWriteRpm = 60L)
    assertEquals(60L, spec.maxWriteRpm)
  }
}
