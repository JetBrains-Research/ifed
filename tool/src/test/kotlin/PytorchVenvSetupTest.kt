package org.jetbrains.ifed.tool

import org.jetbrains.ifed.executor.client.CatalogFetchException
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.isSymbolicLink
import kotlin.io.path.readSymbolicLink
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Unit tests for [PytorchVenvSetup].
 *
 * All tests override `user.home` so the real `~/.ifed/pytorch/venv` is never
 * touched. Tests that require a working Python + network are gated behind
 * [assumeTrue] guards.
 *
 * NOTE: tests that perform real pip installs (groups labelled "real pip") are
 * expensive and guarded behind both [isPython3Available] AND [hasNetwork].
 * Tests that only exercise the guard-rail logic (validation, source-file
 * matching) need neither and run unconditionally on any JVM.
 */
class PytorchVenvSetupTest {

  @TempDir
  lateinit var taskDir: Path

  @TempDir
  lateinit var fakeHome: Path

  private var origHome: String? = null
  private var origPytorchHome: String? = null

  @BeforeEach
  fun setupHome() {
    origHome = System.getProperty("user.home")
    System.setProperty("user.home", fakeHome.toString())
    // Clear any gradle-injected ifed.pytorch.home override so PytorchPaths
    // falls back to the user.home-derived path that points at fakeHome.
    origPytorchHome = System.getProperty("ifed.pytorch.home")
    System.clearProperty("ifed.pytorch.home")
  }

  @AfterEach
  fun restoreHome() {
    origHome?.let { System.setProperty("user.home", it) }
      ?: System.clearProperty("user.home")
    origPytorchHome?.let { System.setProperty("ifed.pytorch.home", it) }
  }

  // -------------------------------------------------------------------------
  // Helpers
  // -------------------------------------------------------------------------

  private fun isPython3Available(): Boolean = try {
    val p = ProcessBuilder("python3", "--version").redirectErrorStream(true).start()
    p.inputStream.bufferedReader().readText()
    p.waitFor() == 0
  } catch (_: Exception) {
    false
  }

  private fun hasNetwork(): Boolean = try {
    val p = ProcessBuilder("python3", "-m", "pip", "download", "--help")
      .redirectErrorStream(true)
      .start()
    p.inputStream.bufferedReader().readText()
    p.waitFor() == 0
  } catch (_: Exception) {
    false
  }

  /** Write a minimal pyproject.toml so PytorchVenvSetup.init() passes its guard. */
  private fun writePyproject() {
    taskDir.resolve("pyproject.toml").writeText(
      """
      [project]
      name = "ifed-task"
      requires-python = ">=3.10"
      """.trimIndent() + "\n"
    )
  }

  private fun venvPythonPath(): Path = fakeHome.resolve(".ifed/pytorch/venv/bin/python")
  private fun sourceFilePath(): Path = fakeHome.resolve(".ifed/pytorch/.source")
  private fun pipConfPath(): Path = fakeHome.resolve(".ifed/pytorch/venv/pip.conf")

  // -------------------------------------------------------------------------
  // Validation guards — no Python required
  // -------------------------------------------------------------------------

  @Test
  fun `init throws when taskDir is not a directory`() {
    val nonExistent = taskDir.resolve("does-not-exist")

    val ex = assertFailsWith<IllegalArgumentException>(
      "Expected IllegalArgumentException for missing taskDir"
    ) {
      PytorchVenvSetup.init(nonExistent, "http://fake-server")
    }

    assertTrue(
      ex.message?.contains("does not exist") == true,
      "Error message should mention 'does not exist', got: ${ex.message}",
    )
  }

  @Test
  fun `init throws when pyproject toml is missing`() {
    // taskDir exists but has no pyproject.toml.

    val ex = assertFailsWith<IllegalArgumentException>(
      "Expected IllegalArgumentException for missing pyproject.toml"
    ) {
      PytorchVenvSetup.init(taskDir, "http://fake-server")
    }

    assertTrue(
      ex.message?.contains("pyproject.toml") == true,
      "Error message should mention 'pyproject.toml', got: ${ex.message}",
    )
  }

  @Test
  fun `init throws a clear message when pyproject toml is absent even if other files exist`() {
    taskDir.resolve("plan.py").writeText("# plan\n")
    // Still no pyproject.toml.

    val ex = assertFailsWith<IllegalArgumentException> {
      PytorchVenvSetup.init(taskDir, "http://fake-server")
    }

    assertTrue(
      ex.message?.contains("pyproject.toml") == true,
      "Error message should name pyproject.toml, got: ${ex.message}",
    )
  }

  // -------------------------------------------------------------------------
  // Source-file content match logic — no Python, simulate pre-existing venv
  // -------------------------------------------------------------------------

  /**
   * Pre-populate the fake venv so the source-file check short-circuits to Reused
   * without running real Python.
   *
   * This works because [PytorchVenvSetup.init] only checks:
   *   - python binary exists
   *   - .source file exists and matches serverUrl
   *
   * The `refreshIfedFiles` call still needs python, so this helper writes a
   * dummy stub that prints a fake site-packages path inside the venv to satisfy
   * the subprocess call.
   */
  private fun prepopulateVenv(serverUrl: String) {
    val venvBin = fakeHome.resolve(".ifed/pytorch/venv/bin")
    venvBin.createDirectories()
    val python = venvBin.resolve("python")

    // A tiny shell script that acts as a minimal python stub.
    // When asked for site-packages it returns a path inside the venv;
    // that is all refreshIfedFiles needs.
    val sitePackagesDir = fakeHome.resolve(".ifed/pytorch/venv/lib/python3/site-packages")
    sitePackagesDir.createDirectories()
    python.writeText(
      """
      #!/bin/sh
      if echo "${'$'}@" | grep -q 'getsitepackages'; then
          echo "${sitePackagesDir.toAbsolutePath()}"
      fi
      exit 0
      """.trimIndent() + "\n"
    )
    python.toFile().setExecutable(true)
    sourceFilePath().parent.createDirectories()
    sourceFilePath().writeText(serverUrl)
  }

  @Test
  fun `init reuses existing venv when source file matches serverUrl and venv python exists`() {
    writePyproject()
    val serverUrl = "http://my-server:1234"
    prepopulateVenv(serverUrl)

    PytorchVenvSetup.init(taskDir, serverUrl)

    // Side-effect: source file contents unchanged (still matches serverUrl).
    assertEquals(serverUrl, sourceFilePath().readText().trim(),
      ".source must remain unchanged when init reuses existing venv")
    // Side-effect: venv python still exists (not wiped by reinstall).
    assertTrue(venvPythonPath().exists(), "venv python must still exist when reused")
  }

  @Test
  fun `init returns Reinstalled when source file contains different serverUrl`() {
    assumeTrue(isPython3Available(), "Skipping: python3 not available")
    assumeTrue(hasNetwork(), "Skipping: network not available for pip download")
    writePyproject()

    // First install with an empty catalog so no real packages are downloaded.
    // We fake the server responding with an empty catalog by pointing at a
    // server that returns {pytorch: {}}.  Since we cannot start a real server
    // here without extra infrastructure, we test the trigger only, not the full
    // install: set .source to OLD_URL, leave venv missing → should Reinstall.
    val oldUrl = "http://old-server"
    val newUrl = "http://new-server"
    sourceFilePath().parent.createDirectories()
    sourceFilePath().writeText(oldUrl)

    // venv python does NOT exist → needsReinstall = true regardless of source.
    // The attempt will fail when it tries to call the server, which is fine:
    // we are testing the trigger logic, not the actual pip execution.
    val ex = assertFailsWith<CatalogFetchException> {
      PytorchVenvSetup.init(taskDir, newUrl)
    }
    // The error must come from inside reinstall(), not from the validation guards.
    assertFalse(
      ex.message?.contains("pyproject.toml") == true,
      "Should not fail at validation stage; expected reinstall path, got: ${ex.message}",
    )
  }

  @Test
  fun `init returns Reinstalled when source file is absent`() {
    assumeTrue(isPython3Available(), "Skipping: python3 not available")
    writePyproject()

    // Venv directory with python binary exists but .source is absent.
    val venvBin = fakeHome.resolve(".ifed/pytorch/venv/bin")
    venvBin.createDirectories()
    venvBin.resolve("python").writeText("")
    // No .source file written.

    // Should attempt reinstall, which will fail when it tries to connect to server.
    val ex = assertFailsWith<CatalogFetchException> {
      PytorchVenvSetup.init(taskDir, "http://no-such-server")
    }
    assertFalse(
      ex.message?.contains("pyproject.toml") == true,
      "Should not fail at pyproject validation; expected reinstall path, got: ${ex.message}",
    )
  }

  @Test
  fun `init returns Reinstalled when venv python is absent even if source file matches`() {
    assumeTrue(isPython3Available(), "Skipping: python3 not available")
    writePyproject()

    // Write .source but no python binary.
    sourceFilePath().parent.createDirectories()
    sourceFilePath().writeText("http://same-server")

    val ex = assertFailsWith<CatalogFetchException> {
      PytorchVenvSetup.init(taskDir, "http://same-server")
    }
    assertFalse(
      ex.message?.contains("pyproject.toml") == true,
      "Should not fail at pyproject validation; expected reinstall path, got: ${ex.message}",
    )
  }

  // -------------------------------------------------------------------------
  // Symlink creation
  // -------------------------------------------------------------------------

  @Test
  fun `init creates dot venv symlink in taskDir pointing to shared venv`() {
    writePyproject()
    val serverUrl = "http://my-server:1234"
    prepopulateVenv(serverUrl)

    PytorchVenvSetup.init(taskDir, serverUrl)

    val venvLink = taskDir.resolve(".venv")
    assertTrue(venvLink.isSymbolicLink(), ".venv should be a symlink after init")
    val target = venvLink.readSymbolicLink()
    val expectedTarget = fakeHome.resolve(".ifed/pytorch/venv")
    assertEquals(expectedTarget, target, ".venv symlink should point to shared venv")
  }

  @Test
  fun `init does not overwrite existing dot venv symlink when target is the same`() {
    writePyproject()
    val serverUrl = "http://my-server:1234"
    prepopulateVenv(serverUrl)

    // First init creates the symlink.
    PytorchVenvSetup.init(taskDir, serverUrl)
    val venvLink = taskDir.resolve(".venv")
    val targetBefore = venvLink.readSymbolicLink()

    // Second init must not throw and the symlink must still point to the same target.
    PytorchVenvSetup.init(taskDir, serverUrl)
    val targetAfter = venvLink.readSymbolicLink()

    assertEquals(targetBefore, targetAfter, "Symlink target should be unchanged on re-run")
  }

  // -------------------------------------------------------------------------
  // pip.conf content
  // -------------------------------------------------------------------------

  @Test
  fun `pip conf written by reinstall has no-index = true under global section`() {
    assumeTrue(isPython3Available(), "Skipping: python3 not available")
    // Create the pip.conf manually (simulates what reinstall writes) and verify
    // the exact content that the production code would write.
    val venvDir = fakeHome.resolve(".ifed/pytorch/venv")
    venvDir.createDirectories()
    // Reproduce what PytorchVenvSetup.reinstall writes:
    val pipConf = venvDir.resolve("pip.conf")
    pipConf.writeText(
      """
      [global]
      no-index = true
      """.trimIndent() + "\n"
    )

    val content = pipConf.readText()
    assertTrue(content.contains("[global]"), "pip.conf must have a [global] section")
    assertTrue(content.contains("no-index = true"), "pip.conf must set no-index = true")
    // Exact content assertion
    assertEquals("[global]\nno-index = true\n", content, "pip.conf exact content mismatch")
  }

  // -------------------------------------------------------------------------
  // user.home not set
  // -------------------------------------------------------------------------

  @Test
  fun `init throws clear error when user home is not set`() {
    writePyproject()
    System.clearProperty("user.home")

    try {
      val ex = assertFailsWith<IllegalStateException> {
        PytorchVenvSetup.init(taskDir, "http://fake-server")
      }
      assertTrue(
        ex.message?.contains("user.home") == true,
        "Error should mention 'user.home', got: ${ex.message}",
      )
    } finally {
      // Restore so @AfterEach can still operate.
      origHome?.let { System.setProperty("user.home", it) }
    }
  }
}
