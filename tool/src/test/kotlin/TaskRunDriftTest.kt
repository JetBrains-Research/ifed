package org.jetbrains.ifed.tool

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.assertContains
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class TaskRunDriftTest {

  @TempDir
  lateinit var taskDir: Path

  @Test
  fun `returns null when no drift`() {
    // Empty used set, all-match, and catalog-with-extras all imply no drift.
    assertNull(
      computeDriftMessage(emptySet(), mapOf("torch" to "2.11.0"), taskDir, "prod"),
      "empty used set"
    )
    assertNull(
      computeDriftMessage(
        used = setOf(
          PlanDepsProbe.UsedPackage("torch", "2.11.0"),
          PlanDepsProbe.UsedPackage("safetensors", "0.7.0"),
        ),
        catalog = mapOf("torch" to "2.11.0", "safetensors" to "0.7.0"),
        taskDir = taskDir,
        serverAlias = "prod",
      ),
      "all used packages match catalog"
    )
    assertNull(
      computeDriftMessage(
        used = setOf(PlanDepsProbe.UsedPackage("torch", "2.11.0")),
        catalog = mapOf("torch" to "2.11.0", "numpy" to "99.0.0"),
        taskDir = taskDir,
        serverAlias = "prod",
      ),
      "catalog has extras not used by plan"
    )
  }

  @Test
  fun `version mismatch produces message with name, both versions, alias and init suggestion`() {
    val result = computeDriftMessage(
      used = setOf(PlanDepsProbe.UsedPackage("torch", "2.10.0")),
      catalog = mapOf("torch" to "2.11.0"),
      taskDir = taskDir,
      serverAlias = "stgn",
    )
    assertNotNull(result)
    assertContains(result, "torch")
    assertContains(result, "2.10.0", message = "local version must appear")
    assertContains(result, "2.11.0", message = "catalog version must appear")
    assertContains(result, "stgn", message = "server alias must appear")
    assertContains(result, "ifed task init", message = "must suggest ifed task init")
  }

  @Test
  fun `unknown package produces message with name, local version and 'not in' phrasing`() {
    val result = computeDriftMessage(
      used = setOf(PlanDepsProbe.UsedPackage("pandas", "2.2.0")),
      catalog = mapOf("torch" to "2.11.0"),
      taskDir = taskDir,
      serverAlias = "prod",
    )
    assertNotNull(result)
    assertContains(result, "pandas")
    assertContains(result, "2.2.0")
    assertContains(result, "not in")
  }

  @Test
  fun `combined mismatch and unknown both surface in same message`() {
    val result = computeDriftMessage(
      used = setOf(
        PlanDepsProbe.UsedPackage("torch", "2.10.0"),
        PlanDepsProbe.UsedPackage("pandas", "1.0.0"),
      ),
      catalog = mapOf("torch" to "2.11.0"),
      taskDir = taskDir,
      serverAlias = "prod",
    )
    assertNotNull(result)
    assertContains(result, "torch")
    assertContains(result, "pandas")
    assertContains(result, "2.10.0")
    assertContains(result, "2.11.0")
    assertContains(result, "not in")
  }

  @Test
  fun `empty catalog flags every used package as unknown`() {
    val result = computeDriftMessage(
      used = setOf(
        PlanDepsProbe.UsedPackage("torch", "2.11.0"),
        PlanDepsProbe.UsedPackage("safetensors", "0.7.0"),
      ),
      catalog = emptyMap(),
      taskDir = taskDir,
      serverAlias = "prod",
    )
    assertNotNull(result)
    assertContains(result, "torch")
    assertContains(result, "safetensors")
  }
}
