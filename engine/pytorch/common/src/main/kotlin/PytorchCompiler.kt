package org.jetbrains.ifed.engine.pytorch.common

import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path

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
    val process = ProcessBuilder(command)
      .redirectErrorStream(true)
      .start()
    val processOutput = process.inputStream.bufferedReader().readText()
    val exitCode = process.waitFor()
    if (exitCode != 0) {
      log.error("ifed_compiler failed:\n{}", processOutput)
      if (processOutput.contains("No module named 'ifed_compiler'") || // ytodo: very brittle error check
          processOutput.contains("No module named 'ifed'")) {
        error("IFED Python packages not installed in venv. Re-run ifed task run/test so the PyTorch env can be prepared.")
      }
      val errorLine = processOutput.lines()
        .lastOrNull { it.isNotBlank() && it.contains(": ") && !it.startsWith(" ") && !it.startsWith("\t") }
        ?: processOutput.lines().lastOrNull { it.isNotBlank() }
        ?: "unknown error"
      error("Plan compilation failed: $errorLine")
    }
    if (processOutput.isNotBlank()) {
      log.debug("ifed_compiler output:\n{}", processOutput)
    }

    val agentDir = outputDir.resolve("agent")
    val modelPt = agentDir.resolve("model.pt")
    val configJson = agentDir.resolve("config.json")

    val federateConfig = FederateConfigJson.parse(configJson)

    val initState = outputDir.resolve("init_state.pt").takeIf { it.toFile().exists() }
    log.debug("Compiled model: class={}, output={}, initState={}", federateConfig.modelClass, modelPt, initState)
    return CompileResult(modelPt, federateConfig, configJson, initState)
  }
}
