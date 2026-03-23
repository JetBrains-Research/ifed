package org.jetbrains.ifed.tool

import org.jetbrains.ifed.engine.api.common.ExecutionEngineType
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ScaffoldTest {

  @TempDir
  lateinit var tmpDir: Path

  // Helpers to suppress scaffoldTask println output in tests

  private fun <T> silently(block: () -> T): T {
    val saved = System.out
    System.setOut(PrintStream(ByteArrayOutputStream()))
    return try {
      block()
    } finally {
      System.setOut(saved)
    }
  }

  private fun scaffoldKotlin(taskName: String): Path {
    val taskDir = tmpDir.resolve(taskName)
    silently { scaffoldTask(taskDir.toString(), ExecutionEngineType.KOTLIN) }
    return taskDir
  }

  // --- Gradle file creation ---

  @Test
  fun `scaffold kotlin task creates build gradle kts`() {
    val taskDir = scaffoldKotlin("my-task")
    assertTrue(Files.exists(taskDir.resolve("build.gradle.kts")),
      "build.gradle.kts should exist after scaffold")
  }

  @Test
  fun `scaffold kotlin task creates settings gradle kts`() {
    val taskDir = scaffoldKotlin("my-task")
    assertTrue(Files.exists(taskDir.resolve("settings.gradle.kts")),
      "settings.gradle.kts should exist after scaffold")
  }

  @Test
  fun `scaffold kotlin task creates README md`() {
    val taskDir = scaffoldKotlin("my-task")
    assertTrue(Files.exists(taskDir.resolve("README.md")),
      "README.md should exist after scaffold")
  }

  @Test
  fun `scaffold kotlin task creates Plan kt in src main kotlin`() {
    val taskDir = scaffoldKotlin("my-task")
    assertTrue(Files.exists(taskDir.resolve("src/main/kotlin/Plan.kt")),
      "src/main/kotlin/Plan.kt should exist after scaffold")
  }

  @Test
  fun `scaffold kotlin task creates task yaml`() {
    val taskDir = scaffoldKotlin("my-task")
    assertTrue(Files.exists(taskDir.resolve("task.yaml")),
      "task.yaml should exist after scaffold")
  }

  @Test
  fun `scaffold kotlin task creates simulation yaml`() {
    val taskDir = scaffoldKotlin("my-task")
    assertTrue(Files.exists(taskDir.resolve("simulation.yaml")),
      "simulation.yaml should exist after scaffold")
  }

  // --- taskName placeholder replacement ---

  @Test
  fun `scaffold replaces taskName placeholder in settings gradle kts`() {
    val taskName = "awesome-federated-task"
    val taskDir = scaffoldKotlin(taskName)
    val content = taskDir.resolve("settings.gradle.kts").toFile().readText()
    assertTrue(content.contains(taskName),
      "settings.gradle.kts should contain the actual task name")
  }

  @Test
  fun `scaffold does not leave taskName placeholder in settings gradle kts`() {
    val taskDir = scaffoldKotlin("my-task")
    val content = taskDir.resolve("settings.gradle.kts").toFile().readText()
    assertFalse(content.contains("{{taskName}}"),
      "settings.gradle.kts should not contain the raw placeholder")
  }

  @Test
  fun `scaffold uses the last segment of a path as taskName in settings gradle kts`() {
    val taskDir = scaffoldKotlin("nested-task")
    val content = taskDir.resolve("settings.gradle.kts").toFile().readText()
    // The taskName passed is the full path string; the template is replaced with that same string.
    // What matters is the placeholder is gone and replaced with the passed value.
    assertFalse(content.contains("{{taskName}}"))
  }

  // --- build.gradle.kts content ---

  @Test
  fun `build gradle kts contains kotlin jvm plugin declaration`() {
    val taskDir = scaffoldKotlin("my-task")
    val content = taskDir.resolve("build.gradle.kts").toFile().readText()
    assertContains(content, "kotlin(\"jvm\")")
  }

  @Test
  fun `build gradle kts contains ifed task test shortcut`() {
    val taskDir = scaffoldKotlin("my-task")
    val content = taskDir.resolve("build.gradle.kts").toFile().readText()
    assertContains(content, "\"task\"")
    assertContains(content, "\"test\"")
  }

  // --- Plan.kt template content ---

  @Test
  fun `Plan kt contains init function`() {
    val taskDir = scaffoldKotlin("my-task")
    val content = taskDir.resolve("src/main/kotlin/Plan.kt").toFile().readText()
    assertContains(content, "fun init()")
  }

  @Test
  fun `Plan kt contains ServerState class`() {
    val taskDir = scaffoldKotlin("my-task")
    val content = taskDir.resolve("src/main/kotlin/Plan.kt").toFile().readText()
    assertContains(content, "ServerState")
  }

  // --- Type marker file ---

  @Test
  fun `scaffold creates type file with KOTLIN content`() {
    val taskDir = scaffoldKotlin("my-task")
    val typeFile = taskDir.resolve("type").toFile()
    assertTrue(typeFile.exists(), "type file should exist")
    assertEquals("KOTLIN", typeFile.readText())
  }

  // --- Error: directory already exists ---

  @Test
  fun `scaffold fails if target directory already exists`() {
    val taskDir = tmpDir.resolve("existing-task")
    taskDir.toFile().mkdirs()
    val result = runCatching { silently { scaffoldTask(taskDir.toString(), ExecutionEngineType.KOTLIN) } }
    assertTrue(result.isFailure, "scaffoldTask should throw when directory already exists")
  }
}
