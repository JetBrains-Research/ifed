package org.jetbrains.ifed.tool

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
 * Imports the task's `plan.py` in a Python subprocess running in the task's
 * venv, then enumerates which installed distributions were actually exercised
 * by the import. Used at `ifed task run` time to detect drift between the
 * client venv and the server's catalog.
 */
object PlanDepsProbe {
  private val log = LoggerFactory.getLogger(PlanDepsProbe::class.java)

  data class UsedPackage(val name: String, val version: String)

  /**
   * Run a probe subprocess in [venvPython] inside [planDir]. Returns the set
   * of `(name, version)` pairs the plan ended up depending on.
   *
   * Throws if the subprocess fails (broken venv, syntax error in plan, etc.) —
   * the captured stderr is included for diagnosis.
   */
  fun probe(venvPython: Path, planDir: Path): Set<UsedPackage> {
    val script = javaClass.getResourceAsStream("/plan-deps-probe.py")
      ?.use { it.bufferedReader().readText() }
      ?: error("plan-deps-probe.py resource not found")

    val scriptFile = Files.createTempFile("ifed-probe-", ".py")
    try {
      scriptFile.toFile().writeText(script)
      val pb = ProcessBuilder(venvPython.toString(), scriptFile.toString())
        .directory(planDir.toFile())
        .redirectErrorStream(false)
      // CPython sets sys.path[0] to the script's directory (the temp dir), not
      // the cwd. Set PYTHONPATH so `import plan` resolves to <planDir>/plan.py.
      pb.environment()["PYTHONPATH"] = planDir.toAbsolutePath().toString()
      val process = pb.start()
      val stdout = process.inputStream.bufferedReader().readText()
      val stderr = process.errorStream.bufferedReader().readText()
      val finished = process.waitFor(30, TimeUnit.SECONDS)
      if (!finished) {
        process.destroyForcibly()
        error("Plan deps probe timed out after 30s (cwd=$planDir)")
      }
      if (process.exitValue() != 0) {
        error("Plan deps probe failed (exit ${process.exitValue()}):\n${stderr.ifBlank { stdout }}")
      }
      val mapper = jacksonObjectMapper()
      val raw: List<List<String>> = mapper.readValue(stdout.trim())
      log.debug("Plan deps probe stdout: {}", stdout.trim())
      return raw.map { UsedPackage(it[0], it[1]) }.toSet()
    } finally {
      Files.deleteIfExists(scriptFile)
    }
  }
}
