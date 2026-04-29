package org.jetbrains.ifed.tool

import org.jetbrains.ifed.common.std.resource
import org.jetbrains.ifed.engine.pytorch.common.PytorchPaths
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.isSymbolicLink
import kotlin.io.path.readSymbolicLink

object PytorchVenvSetup {
  private val log = LoggerFactory.getLogger(PytorchVenvSetup::class.java)
  // Tool-internal Python deps not declared in user's pyproject.toml but required
  // by compile_plan.py and ifed.py runtime helpers.
  private val TOOL_INTERNAL_DEPS = listOf("packaging", "numpy", "jinja2>=3.0")

  /**
   * Set up a pytorch task's Python environment.
   *
   * @param taskDirRaw directory containing pyproject.toml. Will be canonicalized.
   * @param global when true, target ~/.ifed/pytorch/venv (shared) and create
   *   <taskDir>/.venv as a symlink to it. When false, target <taskDir>/.venv
   *   directly.
   *
   * Idempotency:
   *  - Fresh venv (missing or no bin/python): create + install pyproject deps + copy ifed files.
   *  - Existing local venv (`global=false`): leave deps alone, only refresh ifed files
   *    (handles tool-upgrade case).
   *  - Existing global venv (`global=true`): pip install pyproject deps (idempotent;
   *    skipped by pip if already satisfied) + refresh ifed files + ensure symlink.
   */
  fun init(taskDirRaw: Path, global: Boolean) {
    val taskDir = taskDirRaw.toAbsolutePath().normalize()
    require(taskDir.isDirectory()) { "Task directory does not exist: $taskDir" }
    val pyproject = taskDir.resolve("pyproject.toml")
    require(pyproject.exists()) {
      "pyproject.toml not found in $taskDir. `ifed task init` only supports pytorch projects."
    }

    val venvDir = if (global) {
      val home = PytorchPaths.IFED_PYTORCH_HOME
        ?: error("user.home not set; cannot resolve ~/.ifed/pytorch/venv")
      home.resolve("venv")
    } else {
      taskDir.resolve(".venv")
    }
    val python = venvDir.resolve("bin/python")
    val isFresh = !python.exists()

    if (isFresh) {
      println("Creating Python environment at $venvDir ...")
      venvDir.parent?.createDirectories()
      runOrFail("python3", "-m", "venv", venvDir.toString())
    }

    val needsDepInstall = isFresh || global
    if (needsDepInstall) {
      val userDeps = readPyprojectDependencies(pyproject)
      validateDepSpecs(userDeps, pyproject)
      val allDeps = userDeps + TOOL_INTERNAL_DEPS
      println("Installing dependencies: ${allDeps.joinToString()}")
      // `--` separator stops pip flag parsing so deps from pyproject.toml cannot
      // smuggle pip flags like --extra-index-url or --target.
      runOrFail(python.toString(), "-m", "pip", "install", "-q", "--", *allDeps.toTypedArray())
    }

    refreshIfedFiles(python.toString(), venvDir)

    if (global) {
      ensureSymlink(taskDir.resolve(".venv"), venvDir)
    }

    if (!isFresh && !needsDepInstall) {
      println("Refreshed ifed module in $venvDir.")
    }
    if (isFresh) println("Python environment ready.")
  }

  // PEP 508 dep specifiers start with a letter or digit. Reject anything starting
  // with `-` (would smuggle pip flags) or other shell-meaningful prefixes.
  private val PEP508_NAME_HEAD = Regex("^[A-Za-z0-9].*")

  private fun validateDepSpecs(deps: List<String>, source: Path) {
    for (d in deps) {
      require(PEP508_NAME_HEAD.matches(d)) {
        "Invalid dependency '$d' in $source — must start with a letter or digit (PEP 508 distribution name)."
      }
    }
  }

  private fun refreshIfedFiles(python: String, venvDir: Path) {
    val p = ProcessBuilder(python, "-c", "import site; print(site.getsitepackages()[0])")
      .redirectErrorStream(true).start()
    val out = p.inputStream.bufferedReader().readText().trim()
    check(p.waitFor() == 0) { "Failed to query site-packages from $python: $out" }
    val sitePackages = Path.of(out).toAbsolutePath().normalize()
    val venvAbs = venvDir.toAbsolutePath().normalize()
    check(sitePackages.startsWith(venvAbs)) {
      "Suspicious site-packages path '$sitePackages' is outside venv '$venvAbs'"
    }
    sitePackages.resolve("ifed.py").toFile().writeText(resource(this, "ifed.py"))
    sitePackages.resolve("ifed.pyi").toFile().writeText(resource(this, "ifed.pyi"))
  }

  private fun ensureSymlink(linkPath: Path, target: Path) {
    if (linkPath.isSymbolicLink()) {
      val existingTarget = linkPath.readSymbolicLink()
      if (existingTarget == target) return
      log.warn("Replacing $linkPath symlink: $existingTarget -> $target")
      println("Note: replacing existing $linkPath symlink (was: $existingTarget).")
      Files.delete(linkPath)
    } else if (linkPath.exists()) {
      log.warn("$linkPath exists and is not a symlink; leaving it alone")
      println("Note: $linkPath already exists; not replacing.")
      return
    }
    Files.createSymbolicLink(linkPath, target)
  }

  private fun runOrFail(vararg cmd: String) {
    val p = ProcessBuilder(*cmd).redirectErrorStream(true).start()
    val output = p.inputStream.bufferedReader().readText()
    if (p.waitFor() != 0) error("Command failed: ${cmd.first()} (exit ${p.exitValue()})\n$output")
    log.debug("{} output: {}", cmd[0], output)
  }
}
