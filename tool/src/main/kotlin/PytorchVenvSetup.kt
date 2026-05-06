package org.jetbrains.ifed.tool

import kotlinx.coroutines.runBlocking
import org.jetbrains.ifed.common.std.resource
import org.jetbrains.ifed.engine.pytorch.common.PytorchPaths
import org.jetbrains.ifed.executor.client.ExecutorClient
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.isSymbolicLink
import kotlin.io.path.readSymbolicLink
import kotlin.io.path.readText
import kotlin.io.path.writeText

/**
 * Set up a pytorch task's Python environment.
 *
 * Operates on a single shared venv at `~/.ifed/pytorch/venv`. The venv is
 * (re)installed when:
 *   - it does not exist, or
 *   - the recorded source URL (`~/.ifed/pytorch/.source`) differs from the
 *     current `serverUrl`.
 *
 * Reinstallation:
 *   1. Wipe and recreate the venv.
 *   2. Fetch the catalog from the server.
 *   3. `pip download` every catalog entry into a temporary wheel cache.
 *   4. `pip install --no-index --find-links=$tmp <all entries>` in one batch.
 *   5. Delete the wheel cache and write `pip.conf` with `no-index = true`,
 *      so further `pip install <X>` inside the venv has no source to resolve.
 *   6. Refresh `ifed.py` / `ifed.pyi` in site-packages.
 *
 * The task directory's `<taskDir>/.venv` is symlinked to the shared venv so
 * IDEs (PyCharm, VSCode, Cursor) auto-detect it. `pyproject.toml` exists only
 * as an IDE marker; its contents are not parsed.
 */
object PytorchVenvSetup {
  private val log = LoggerFactory.getLogger(PytorchVenvSetup::class.java)

  fun init(taskDirRaw: Path, serverUrl: String, serverAlias: String = serverUrl) {
    val taskDir = taskDirRaw.toAbsolutePath().normalize()
    require(taskDir.isDirectory()) { "Task directory does not exist: $taskDir" }
    val pyproject = taskDir.resolve("pyproject.toml")
    require(pyproject.exists()) {
      "Not a pytorch task: pyproject.toml not found in $taskDir."
    }

    val venvDir = PytorchPaths.requirePytorchVenv()
    val home = venvDir.parent
    val sourceFile = home.resolve(".source")
    val python = venvDir.resolve("bin/python")

    val needsReinstall = when {
      !python.exists() -> true
      !sourceFile.exists() -> true
      sourceFile.readText().trim() != serverUrl -> true
      else -> false
    }

    if (needsReinstall) {
      reinstall(home, venvDir, sourceFile, serverUrl)
      println("PyTorch venv installed (catalog from $serverAlias).")
    } else {
      refreshIfedFiles(python.toString(), venvDir)
      println("PyTorch venv up to date.")
    }

    ensureSymlink(taskDir.resolve(".venv"), venvDir)
  }

  private fun reinstall(home: Path, venvDir: Path, sourceFile: Path, serverUrl: String) {
    if (venvDir.exists()) {
      println("Removing existing venv at $venvDir ...")
      venvDir.toFile().deleteRecursively()
    }
    home.createDirectories()
    println("Creating Python environment at $venvDir ...")
    runOrFail("python3", "-m", "venv", venvDir.toString())
    val python = venvDir.resolve("bin/python").toString()

    val catalog = runBlocking { ExecutorClient(serverUrl).use { it.fetchCatalog() } }
    if (catalog.pytorch.isEmpty()) {
      log.warn("Catalog from {} has no pytorch entries; venv left empty.", serverUrl)
    } else {
      val tmpDir = Files.createTempDirectory("ifed-wheels-")
      try {
        val pinned = catalog.pytorch.map { (name, version) -> "$name==$version" }
        println("Downloading wheels for ${pinned.size} package(s) into $tmpDir ...")
        for (spec in pinned) {
          runOrFail(
            python, "-m", "pip", "download",
            "--dest", tmpDir.toString(),
            "--extra-index-url", "https://download.pytorch.org/whl/cpu",
            "--", spec,
          )
        }
        println("Installing dependencies: ${pinned.joinToString()}")
        val installArgs = mutableListOf(
          python, "-m", "pip", "install",
          "--no-index", "--find-links", tmpDir.toString(), "--",
        )
        installArgs.addAll(pinned)
        runOrFail(*installArgs.toTypedArray())
      } finally {
        tmpDir.toFile().deleteRecursively()
      }
    }

    venvDir.resolve("pip.conf").writeText(
      """
      [global]
      no-index = true
      """.trimIndent() + "\n"
    )

    refreshIfedFiles(python, venvDir)
    sourceFile.writeText(serverUrl)
  }

  private fun refreshIfedFiles(python: String, venvDir: Path) {
    val out = runOrFail(python, "-c", "import site; print(site.getsitepackages()[0])").trim()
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
      println("Note: replacing existing $linkPath symlink (was: $existingTarget).")
      Files.delete(linkPath)
    } else if (linkPath.exists()) {
      println("Note: $linkPath already exists; not replacing.")
      return
    }
    Files.createSymbolicLink(linkPath, target)
  }

  private fun runOrFail(vararg cmd: String): String {
    val p = ProcessBuilder(*cmd).redirectErrorStream(true).start()
    val output = p.inputStream.bufferedReader().readText()
    if (p.waitFor() != 0) error("Command failed: ${cmd.first()} (exit ${p.exitValue()})\n$output")
    log.debug("{} output: {}", cmd[0], output)
    return output
  }
}
