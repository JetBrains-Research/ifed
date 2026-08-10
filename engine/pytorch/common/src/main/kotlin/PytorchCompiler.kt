package org.jetbrains.ifed.engine.pytorch.common

import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import kotlin.concurrent.thread

object PytorchCompiler {
  private val log = LoggerFactory.getLogger(PytorchCompiler::class.java)

  data class CompileResult(
    val modelPt: Path,
    val federateConfig: FederateConfigJson,
    val configJson: Path,
    val initState: Path?,
  )

  fun compile(
    venvDir: Path,
    planDir: Path,
    outputDir: Path,
    seedDir: Path? = null,
  ): CompileResult {
    Files.createDirectories(outputDir)
    val python = venvDir.resolve("bin/python").toString()

    val command = buildList {
      add(python); add("-m"); add("ifed_compiler")
      add(planDir.toString()); add(outputDir.toString())
      if (seedDir != null) { add("--seed-dir"); add(seedDir.toString()) }
    }

    log.debug("Running ifed_compiler: {}", command)
    val process = ProcessBuilder(command).start()
    // Streams are read concurrently: draining one to EOF first deadlocks once the other fills its pipe buffer.
    val stdout = StringBuilder()
    val stderr = StringBuilder()
    val outPump = thread { process.inputStream.bufferedReader().forEachLine { stdout.appendLine(it) } }
    val errPump = thread { process.errorStream.bufferedReader().forEachLine { stderr.appendLine(it) } }
    val exitCode = process.waitFor()
    outPump.join()
    errPump.join()
    val errorOutput = stderr.toString()
    if (exitCode != 0) {
      log.error("ifed_compiler failed:\nstdout:\n{}\nstderr:\n{}", stdout, errorOutput)
      if (errorOutput.contains("No module named 'ifed_compiler'") || // ytodo: very brittle error check
          errorOutput.contains("No module named 'ifed'")) {
        error("IFED Python packages not installed in venv. Re-run ifed task run/test so the PyTorch env can be prepared.")
      }
      error("Plan compilation failed: ${pythonError(errorOutput)}")
    }
    if (stdout.isNotBlank()) {
      log.debug("ifed_compiler output:\n{}", stdout)
    }

    val agentDir = outputDir.resolve("agent")
    val modelPt = agentDir.resolve("model.pt")
    val configJson = agentDir.resolve("config.json")

    val federateConfig = FederateConfigJson.parse(configJson)

    val initState = outputDir.resolve("init_state.pt").takeIf { it.toFile().exists() }
    log.debug("Compiled model: class={}, output={}, initState={}", federateConfig.modelClass, modelPt, initState)
    return CompileResult(modelPt, federateConfig, configJson, initState)
  }

  private val EXCEPTION_HEADER = Regex("""^[A-Za-z_][\w.]*(Error|Exception|Interrupt)(: .*)?$""")

  // Everything from the last header to the end: keeps multi-line messages, and picks the final
  // exception of a chained traceback — the one the plan author actually caused.
  internal fun pythonError(stderr: String): String {
    val lines = stderr.lines()
    val start = lines.indexOfLast { EXCEPTION_HEADER.matches(it) }
    if (start < 0) return lines.lastOrNull { it.isNotBlank() } ?: "unknown error"
    return lines.drop(start).joinToString("\n").trim()
  }
}
