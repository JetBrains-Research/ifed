package org.jetbrains.ifed.tool

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.engine.api.common.ExecutionEngineType
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Tag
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

  private fun <T> silently(block: suspend () -> T): T {
    val saved = System.out
    System.setOut(PrintStream(ByteArrayOutputStream()))
    return try {
      runBlocking { block() }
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
  fun `scaffold kotlin task creates build gradle kts`() = runTest {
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
    // Scaffold.kt computes projectName as taskDir.name (the leaf segment), not the full path,
    // so the substituted value must be exactly the leaf "nested-task".
    assertTrue(content.contains("nested-task"))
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
  fun `build gradle kts contains ifed task play shortcut`() {
    val taskDir = scaffoldKotlin("my-task")
    val content = taskDir.resolve("build.gradle.kts").toFile().readText()
    assertContains(content, "\"task\"")
    assertContains(content, "\"play\"")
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

  // --- PyTorch: Makefile template content (pure unit tests, no Python venv required) ---

  private fun pytorchMakefileTemplate(): String {
    return checkNotNull(
      ScaffoldTest::class.java.classLoader.getResourceAsStream("templates/pytorch/Makefile")
    ) { "templates/pytorch/Makefile not found on classpath" }
      .bufferedReader().readText()
  }

  @Test
  fun `pytorch Makefile template contains play target`() {
    val content = pytorchMakefileTemplate()
    assertTrue(content.contains("play:"), "Makefile template should declare a 'play' target")
  }

  @Test
  fun `pytorch Makefile template contains simulate target`() {
    val content = pytorchMakefileTemplate()
    assertTrue(content.contains("simulate:"), "Makefile template should declare a 'simulate' target")
  }

  @Test
  fun `pytorch Makefile template contains stgn target`() {
    val content = pytorchMakefileTemplate()
    assertTrue(content.contains("stgn:"), "Makefile template should declare a 'stgn' target")
  }

  @Test
  fun `pytorch Makefile template contains prod target`() {
    val content = pytorchMakefileTemplate()
    assertTrue(content.contains("prod:"), "Makefile template should declare a 'prod' target")
  }

  @Test
  fun `kotlin build gradle template contains prod task`() {
    val content = checkNotNull(
      ScaffoldTest::class.java.classLoader.getResourceAsStream("templates/kotlin/build.gradle.kts")
    ) { "templates/kotlin/build.gradle.kts not found on classpath" }
      .bufferedReader().readText()
    assertTrue(content.contains("\"prod\""), "build.gradle.kts template should register a 'prod' task")
  }

  @Test
  fun `pytorch Makefile template contains ifed binary resolution line`() {
    val content = pytorchMakefileTemplate()
    // The line detects whether ~/.local/ifed/ifed exists; if so uses it, otherwise falls back to 'ifed' on PATH
    assertTrue(content.contains("IFED :="), "Makefile template should assign the IFED variable")
    assertTrue(content.contains("~/.local/ifed/ifed"), "Makefile template should reference the local ifed binary path")
  }

  // --- PyTorch: pyproject.toml template content (pure unit tests, no Python venv required) ---

  private fun pytorchPyprojectTemplate(): String {
    return checkNotNull(
      ScaffoldTest::class.java.classLoader.getResourceAsStream("pyproject.toml")
    ) { "engine pyproject.toml not found on classpath" }
      .bufferedReader().readText()
  }

  @Test
  fun `pytorch pyproject toml template declares minimal project block`() {
    val content = pytorchPyprojectTemplate()
    assertTrue(
      content.contains("[project]"),
      "pyproject.toml template must declare a [project] block"
    )
    assertTrue(
      content.contains("requires-python"),
      "pyproject.toml template must declare requires-python"
    )
  }

  @Test
  fun `pytorch pyproject toml template has dependencies list`() {
    val content = pytorchPyprojectTemplate()
    assertTrue(
      content.contains("dependencies = ["),
      "pyproject.toml template must declare [project.dependencies]"
    )
    assertTrue(
      content.contains("torch=="),
      "pyproject.toml template must pin torch"
    )
  }

  // --- PyTorch: end-to-end (requires python3 on PATH; skipped otherwise) ---

  private fun isPython3Available(): Boolean = try {
    val p = ProcessBuilder("python3", "--version").redirectErrorStream(true).start()
    p.inputStream.bufferedReader().readText()
    p.waitFor() == 0
  } catch (_: Exception) {
    false
  }

  // --- PyTorch: pyproject.toml end-to-end ---

  @Test
  @Tag("pytorch")
  fun `scaffold pytorch task creates pyproject toml`() {
    assumeTrue(isPython3Available(), "Skipping: python3 not available")
    val taskDir = scaffoldPytorch("my-pytorch-task")
    assertTrue(
      Files.exists(taskDir.resolve("pyproject.toml")),
      "pyproject.toml should exist after scaffolding a PyTorch task"
    )
  }

  @Test
  @Tag("pytorch")
  fun `scaffold pytorch task pyproject toml declares project block`() {
    assumeTrue(isPython3Available(), "Skipping: python3 not available")
    val taskDir = scaffoldPytorch("my-pytorch-task")
    val content = taskDir.resolve("pyproject.toml").toFile().readText()
    assertTrue(
      content.contains("[project]"),
      "pyproject.toml should contain a [project] block after scaffold"
    )
  }

  @Test
  @Tag("pytorch")
  fun `scaffold pytorch task pyproject toml does not contain engine project name`() {
    assumeTrue(isPython3Available(), "Skipping: python3 not available")
    val taskDir = scaffoldPytorch("my-pytorch-task")
    val content = taskDir.resolve("pyproject.toml").toFile().readText()
    assertFalse(
      content.contains("ifed-pytorch-engine"),
      "pyproject.toml must not contain the engine project name after scaffold"
    )
  }

  @Test
  @Tag("pytorch")
  fun `scaffold pytorch task pyproject toml has dependencies list with sdk`() {
    assumeTrue(isPython3Available(), "Skipping: python3 not available")
    val taskDir = scaffoldPytorch("real-task-name")
    val content = taskDir.resolve("pyproject.toml").toFile().readText()
    assertTrue(
      content.contains("dependencies = ["),
      "pyproject.toml must declare [project.dependencies]"
    )
    assertTrue(
      content.contains("ifed-player=="),
      "pyproject.toml must pin ifed-player"
    )
  }

  // --- PyTorch: end-to-end scaffoldTask ---

  private fun scaffoldPytorch(taskName: String): Path {
    val taskDir = tmpDir.resolve(taskName)
    silently { scaffoldTask(taskDir.toString(), ExecutionEngineType.PYTORCH) }
    return taskDir
  }

  @Test
  @Tag("pytorch")
  fun `scaffold pytorch task creates Makefile`() {
    assumeTrue(isPython3Available(), "Skipping: python3 not available")
    val taskDir = scaffoldPytorch("my-pytorch-task")
    assertTrue(
      Files.exists(taskDir.resolve("Makefile")),
      "Makefile should exist after scaffolding a PyTorch task"
    )
  }

  @Test
  @Tag("pytorch")
  fun `scaffold pytorch task creates type file with PYTORCH content`() {
    assumeTrue(isPython3Available(), "Skipping: python3 not available")
    val taskDir = scaffoldPytorch("my-pytorch-task")
    val typeFile = taskDir.resolve("type").toFile()
    assertTrue(typeFile.exists(), "type file should exist after scaffolding a PyTorch task")
    assertEquals("PYTORCH", typeFile.readText())
  }

  @Test
  @Tag("pytorch")
  fun `scaffold pytorch task creates task yaml`() {
    assumeTrue(isPython3Available(), "Skipping: python3 not available")
    val taskDir = scaffoldPytorch("my-pytorch-task")
    assertTrue(
      Files.exists(taskDir.resolve("task.yaml")),
      "task.yaml should exist after scaffolding a PyTorch task"
    )
  }

  @Test
  @Tag("pytorch")
  fun `scaffold pytorch task creates simulation yaml`() {
    assumeTrue(isPython3Available(), "Skipping: python3 not available")
    val taskDir = scaffoldPytorch("my-pytorch-task")
    assertTrue(
      Files.exists(taskDir.resolve("simulation.yaml")),
      "simulation.yaml should exist after scaffolding a PyTorch task"
    )
  }

  @Test
  fun `scaffold pytorch fails if target directory already exists`() {
    val taskDir = tmpDir.resolve("existing-pytorch-task")
    taskDir.toFile().mkdirs()
    val result = runCatching { silently { scaffoldTask(taskDir.toString(), ExecutionEngineType.PYTORCH) } }
    assertTrue(result.isFailure, "scaffoldTask should throw when directory already exists for PyTorch")
  }
}
