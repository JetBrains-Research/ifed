package org.jetbrains.ifed.tool

import org.jetbrains.ifed.common.types.MetricsSpec
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

class TaskSpecParseTest {
  @TempDir
  lateinit var tmpDir: Path

  private fun writeTaskYaml(content: String): Path {
    tmpDir.resolve("task.yaml").toFile().writeText(content)
    return tmpDir
  }

  @Test
  fun metricsBlockWithBackendAndProjectIsParsed() {
    val dir = writeTaskYaml(
      """
      metrics:
        backend: trackio
        project: churn-v3
      """.trimIndent()
    )
    val spec = parseTaskSpec(dir)
    assertNotNull(spec.metrics)
    assertEquals("trackio", spec.metrics!!.backend)
    assertEquals("churn-v3", spec.metrics!!.project)
  }

  @Test
  fun absentMetricsBlockParsesToNull() {
    val dir = writeTaskYaml("iterations: 3\n")
    val spec = parseTaskSpec(dir)
    assertNull(spec.metrics, "absent metrics block must parse to null")
  }

  @Test
  fun emptyMetricsBlockParsesToNonNullWithNullFields() {
    val dir = writeTaskYaml("metrics: {}\n")
    val spec = parseTaskSpec(dir)
    assertNotNull(spec.metrics, "empty metrics block must parse to a non-null MetricsSpec")
    assertNull(spec.metrics!!.backend, "backend must be null when not specified")
    assertNull(spec.metrics!!.project, "project must be null when not specified")
  }

  @Test
  fun metricsBlockWithOnlyBackendLeavesProjectNull() {
    val dir = writeTaskYaml(
      """
      metrics:
        backend: stdout
      """.trimIndent()
    )
    val spec = parseTaskSpec(dir)
    assertNotNull(spec.metrics)
    assertEquals("stdout", spec.metrics!!.backend)
    assertNull(spec.metrics!!.project)
  }

  @Test
  fun metricsBlockWithOnlyProjectLeavesBackendNull() {
    val dir = writeTaskYaml(
      """
      metrics:
        project: my-project
      """.trimIndent()
    )
    val spec = parseTaskSpec(dir)
    assertNotNull(spec.metrics)
    assertNull(spec.metrics!!.backend)
    assertEquals("my-project", spec.metrics!!.project)
  }

  @Test
  fun defaultedMetricsFillsBackendAndProjectWhenOmitted() {
    val defaulted = defaultedMetrics(MetricsSpec(backend = null, project = null), "iris-demo")
    assertEquals(MetricsSpec(backend = "stdout", project = "iris-demo"), defaulted)
  }

  @Test
  fun defaultedMetricsKeepsExplicitBackendAndProject() {
    val defaulted = defaultedMetrics(MetricsSpec(backend = "trackio", project = "churn-v3"), "iris-demo")
    assertEquals(MetricsSpec(backend = "trackio", project = "churn-v3"), defaulted)
  }

  @Test
  fun defaultedMetricsStaysNullWhenBlockAbsent() {
    assertNull(defaultedMetrics(null, "iris-demo"))
  }

  @Test
  fun sanitizeProjectKeepsAllowedNames() {
    assertEquals("pytorch-iris-classification", sanitizeProject("pytorch-iris-classification"))
    assertEquals("churn_v3.1", sanitizeProject("churn_v3.1"))
  }

  @Test
  fun sanitizeProjectMapsUnsupportedCharsToDot() {
    assertEquals("my.project.", sanitizeProject("my project!"))
    assertEquals("a.b.c", sanitizeProject("a/b c"))
  }

  @Test
  fun sanitizeProjectDropsLeadingNonAlnum() {
    assertEquals("hidden", sanitizeProject(".hidden"))
    assertEquals("weird.name", sanitizeProject("@weird#name"))
  }

  @Test
  fun sanitizeProjectFallsBackToIfedWhenEmpty() {
    assertEquals("ifed", sanitizeProject(""))
    assertEquals("ifed", sanitizeProject("@#$"))
  }

  @Test
  fun sanitizeProjectCapsLengthAt128() {
    assertEquals(128, sanitizeProject("a".repeat(200)).length)
  }

  @Test
  fun otherFieldsAreUnaffectedByMetricsBlock() {
    val dir = writeTaskYaml(
      """
      iterations: 5
      cardinality: 4
      metrics:
        backend: trackio
        project: test-proj
      """.trimIndent()
    )
    val spec = parseTaskSpec(dir)
    assertEquals(5, spec.iterations)
    assertEquals(4, spec.cardinality)
    assertEquals("trackio", spec.metrics!!.backend)
    assertEquals("test-proj", spec.metrics!!.project)
  }
}
