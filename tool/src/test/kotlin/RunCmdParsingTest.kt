package org.jetbrains.ifed.tool

import kotlinx.cli.ExperimentalCli
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class RunCmdParsingTest {
  // ---- argument grammar ----

  @Test
  fun `splits run-flags, script, and forwarded script args at the script`() {
    val p = RunCmdParsing.parse(listOf("--server", "http://h:1", "main.py", "--epochs", "3"))
    assertEquals("http://h:1", p.server)
    assertEquals("main.py", p.script)
    assertEquals(listOf("--epochs", "3"), p.scriptArgs)
    assertEquals(RunTargetMode.SERVER, p.mode)
  }

  @Test
  fun `empty script args are allowed`() {
    val p = RunCmdParsing.parse(listOf("main.py"))
    assertEquals("main.py", p.script)
    assertEquals(emptyList<String>(), p.scriptArgs)
    assertEquals(RunTargetMode.DISCOVER, p.mode)
  }

  @Test
  fun `server and simulate are mutually exclusive`() {
    val p = RunCmdParsing.parse(listOf("--server", "http://h", "--simulate", "sim.yaml", "main.py"))
    assertThrows(IllegalArgumentException::class.java) { p.mode }
  }

  @Test
  fun `equals form and plain flag parse`() {
    val p = RunCmdParsing.parse(listOf("--server=http://h:2", "--plain", "run.py", "x"))
    assertEquals("http://h:2", p.server)
    assertEquals(true, p.plain)
    assertEquals(listOf("x"), p.scriptArgs)
  }

  @Test
  fun `unknown flag before the script is rejected`() {
    assertThrows(IllegalArgumentException::class.java) {
      RunCmdParsing.parse(listOf("--bogus", "main.py"))
    }
  }

  @Test
  fun `flag-looking arguments after the script are forwarded unchanged`() {
    val p = RunCmdParsing.parse(listOf("main.py", "--plain", "--server", "child-value"))
    assertEquals(false, p.plain)
    assertNull(p.server)
    assertEquals(listOf("--plain", "--server", "child-value"), p.scriptArgs)
  }

  @Test
  fun `missing script is rejected`() {
    assertThrows(IllegalArgumentException::class.java) {
      RunCmdParsing.parse(listOf("--server", "http://h"))
    }
  }

  @Test
  @OptIn(ExperimentalCli::class)
  fun `run appears in the main command surface`() {
    assertEquals(true, mainSubcommands().any { it.name == "run" })
  }

  // ---- script + discovery ----

  @Test
  fun `resolveScript resolves relative paths and symlinks`(@TempDir dir: Path) {
    val real = dir.resolve("main.py")
    Files.writeString(real, "print(1)")
    val link = dir.resolve("link.py")
    Files.createSymbolicLink(link, real)
    val resolved = RunCmdParsing.resolveScript("link.py", dir)
    assertEquals(real.toRealPath(), resolved)
  }

  @Test
  fun `resolveScript rejects a missing file`(@TempDir dir: Path) {
    assertThrows(IllegalArgumentException::class.java) {
      RunCmdParsing.resolveScript("nope.py", dir)
    }
  }

  @Test
  fun `discovery finds the nearest simulation yaml and stops at the git root`(@TempDir dir: Path) {
    val repo = dir.resolve("repo")
    Files.createDirectories(repo.resolve(".git"))
    Files.writeString(repo.resolve("simulation.yaml"), "- datasets: []\n")
    val nested = repo.resolve("a/b")
    Files.createDirectories(nested)
    assertEquals(repo.resolve("simulation.yaml").toRealPath(), RunCmdParsing.discoverSimulationYaml(nested))
  }

  @Test
  fun `discovery returns null when none exists within the repo`(@TempDir dir: Path) {
    val repo = dir.resolve("repo")
    Files.createDirectories(repo.resolve(".git"))
    val nested = repo.resolve("a/b")
    Files.createDirectories(nested)
    assertNull(RunCmdParsing.discoverSimulationYaml(nested))
  }

  @Test
  fun `resolvePython falls back to python3 then python`() {
    val fake = Path.of("/usr/bin/python3")
    val script = Path.of("/task/main.py")
    assertEquals(fake, RunCmdParsing.resolvePython(script) { if (it == "python3") fake else null })
    val py = Path.of("/usr/bin/python")
    assertEquals(py, RunCmdParsing.resolvePython(script) { if (it == "python") py else null })
    assertThrows(IllegalStateException::class.java) { RunCmdParsing.resolvePython(script) { null } }
  }

  @Test
  fun `resolvePython prefers an executable script local virtual environment`(@TempDir dir: Path) {
    val script = dir.resolve("task/main.py")
    Files.createDirectories(script.parent)
    Files.writeString(script, "print(1)")
    val venvPython = script.parent.resolve(".venv/bin/python")
    Files.createDirectories(venvPython.parent)
    Files.writeString(venvPython, "#!/bin/sh\n")
    venvPython.toFile().setExecutable(true)

    assertEquals(
      venvPython,
      RunCmdParsing.resolvePython(script) { Path.of("/usr/bin/python3") },
    )
  }

  // ---- exit-code precedence ----

  @Test
  fun `exit code precedence`() {
    // interrupt dominates
    assertEquals(130, RunSupervisor.computeExitCode(childExit = 0, unfinishedTasks = 3, interrupted = true, cleanupFailed = true))
    // a nonzero child code is preserved even when cleanup fails
    assertEquals(7, RunSupervisor.computeExitCode(childExit = 7, unfinishedTasks = 0, interrupted = false, cleanupFailed = true))
    // clean child but unfinished tasks -> 1
    assertEquals(1, RunSupervisor.computeExitCode(childExit = 0, unfinishedTasks = 2, interrupted = false, cleanupFailed = false))
    // clean child, cleanup failure -> 1
    assertEquals(1, RunSupervisor.computeExitCode(childExit = 0, unfinishedTasks = 0, interrupted = false, cleanupFailed = true))
    // fully clean -> 0
    assertEquals(0, RunSupervisor.computeExitCode(childExit = 0, unfinishedTasks = 0, interrupted = false, cleanupFailed = false))
  }
}
