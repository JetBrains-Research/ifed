package org.jetbrains.ifed.engine.pytorch.server

import org.jetbrains.ifed.common.std.resource
import org.jetbrains.ifed.engine.pytorch.common.Pyproject
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.exists
import kotlin.io.path.readText

class PerTaskVenvBuilder(
  private val baseVenvDir: Path,
  private val workRoot: Path,
  private val policy: PipInstallPolicy,
  private val catalog: Map<String, String>,
) {
  companion object {
    private val log = LoggerFactory.getLogger(PerTaskVenvBuilder::class.java)
  }

  fun build(workerId: String, pyprojectFile: Path): Path {
    val deps = Pyproject.parse(pyprojectFile.readText(), catalog)
    Pyproject.validateAgainstCatalog(deps, catalog, "server")

    val target = workRoot.resolve(workerId)
    if (target.exists()) {
      log.info("Removing existing worker venv: {}", target)
      target.toFile().deleteRecursively()
    }

    val basePython = baseVenvDir.resolve("bin/python").toString()
    exec(listOf(basePython, "-m", "venv", target.toString()))

    // Symlink base venv packages into per-task venv so the C++ bridge sees them
    val baseSitePackages = Path.of(exec(listOf(basePython, "-c", "import site; print(site.getsitepackages()[0])")).trim())
    val targetPython = target.resolve("bin/python").toString()
    val taskSitePackages = Path.of(exec(listOf(targetPython, "-c", "import site; print(site.getsitepackages()[0])")).trim())
    for (entry in baseSitePackages.toFile().listFiles() ?: emptyArray()) {
      val link = taskSitePackages.resolve(entry.name)
      if (!link.exists()) Files.createSymbolicLink(link, entry.toPath().toAbsolutePath())
    }
    log.info("Created per-task venv: {}", target)

    if (deps.extras.isNotEmpty()) {
      val targetPython = target.resolve("bin/python").toString()
      val command = mutableListOf(
        targetPython, "-m", "pip", "install", "--no-deps", "--only-binary", ":all:",
      )
      if (policy.indexUrl.isNotEmpty()) {
        command.addAll(listOf("--index-url", policy.indexUrl))
      }
      for (host in policy.extraAllowedHosts) {
        command.addAll(listOf("--trusted-host", host))
      }
      command.addAll(deps.extras.map { it.raw })
      log.info("Installing extras: {}", deps.extras.map { it.raw })
      exec(command, policy.timeoutSecs)
    }

    refreshIfedFiles(target)
    return target
  }

  fun delete(workerId: String) {
    val target = workRoot.resolve(workerId)
    if (target.exists()) {
      target.toFile().deleteRecursively()
      log.info("Deleted worker venv: {}", target)
    }
  }

  fun sweepOrphans() {
    val dir = workRoot.toFile()
    if (!dir.isDirectory) return
    val children = dir.listFiles() ?: return
    for (child in children) {
      child.deleteRecursively()
      log.info("Swept orphan venv: {}", child)
    }
  }

  private fun refreshIfedFiles(venvDir: Path) {
    val python = venvDir.resolve("bin/python").toString()
    val siteDir = exec(listOf(python, "-c", "import site; print(site.getsitepackages()[0])")).trim()
    val sitePackages = Path.of(siteDir).toRealPath()
    sitePackages.resolve("ifed.py").toFile().writeText(resource(this, "ifed.py"))
    sitePackages.resolve("ifed.pyi").toFile().writeText(resource(this, "ifed.pyi"))
  }

  private fun exec(command: List<String>, timeoutSecs: Long = 60): String {
    val process = ProcessBuilder(command)
      .redirectErrorStream(true)
      .start()
    val output = process.inputStream.bufferedReader().readText()
    val finished = process.waitFor(timeoutSecs, TimeUnit.SECONDS)
    if (!finished) {
      process.destroyForcibly()
      error("Command timed out after ${timeoutSecs}s: ${command.joinToString(" ")}")
    }
    check(process.exitValue() == 0) {
      "Command failed (exit ${process.exitValue()}): ${command.joinToString(" ")}\n$output"
    }
    return output
  }
}
