package org.jetbrains.ifed.engine.pytorch.common

import org.jetbrains.ifed.common.std.resource
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path

/**
 * Compiles a Python plan file containing an nn.Module into TorchScript model artifacts.
 * Uses the compile_plan.py script from resources via a Python subprocess.
 */
object PytorchCompiler {
  private val log = LoggerFactory.getLogger(PytorchCompiler::class.java)
  private val compilerScript: String by lazy { resource(this, "compile_plan.py") }
  private val builderTemplate: String by lazy { resource(this, "builder_template.py.tmpl") }
  private val ifedModule: String by lazy { resource(this, "ifed.py") }

  data class CompileResult(
    val modelPt: Path,
    val modelClass: String,
    val builderPts: Map<String, Path>,
    val federateConfig: FederateConfigJson?,
  )

  /**
   * Compile plan.py into a TorchScript model.pt and extract the model class name.
   * If [exportWeights] is true, also exports initial model weights as safetensors.
   * If [builders] is non-empty, also compiles builder functions to TorchScript .pt files.
   * If [extractConfig] is true, also extracts federate config from plan.py.
   */
  fun compile(
    venvDir: Path,
    planPy: Path,
    outputDir: Path,
    exportWeights: Boolean = false,
    extractConfig: Boolean = false,
  ): CompileResult {
    Files.createDirectories(outputDir)
    val compilePy = extractCompiler(outputDir)
    val python = venvDir.resolve("bin/python").toString()
    val modelPtOutput = outputDir.resolve("model.pt")
    val modelClassOutput = outputDir.resolve("model_class.txt")
    val configOutput = outputDir.resolve("federate_config.json")

    val command = mutableListOf(
      python, compilePy.toString(), planPy.toString(),
      modelPtOutput.toString(), modelClassOutput.toString(),
    )
    if (exportWeights) {
      command.add("--export-weights")
      command.add(outputDir.resolve("input_weights.safetensors").toString())
    }
    if (extractConfig) {
      command.add("--extract-config")
      command.add(configOutput.toString())
    }

    log.debug("Running compile_plan.py: {}", command)
    val process = ProcessBuilder(command)
      .redirectErrorStream(true)
      .start()
    val processOutput = process.inputStream.bufferedReader().readText()
    val exitCode = process.waitFor()
    if (exitCode != 0) {
      log.error("compile_plan.py failed:\n{}", processOutput)
      // Extract the Python error line (e.g. "ValueError: ...", "RuntimeError: ...")
      val errorLine = processOutput.lines()
        .lastOrNull { it.isNotBlank() && it.contains(": ") && !it.startsWith(" ") && !it.startsWith("\t") }
        ?: processOutput.lines().lastOrNull { it.isNotBlank() }
        ?: "unknown error"
      error("Plan compilation failed: $errorLine")
    }
    if (processOutput.isNotBlank()) {
      log.debug("compile_plan.py output:\n{}", processOutput)
    }

    val modelClass = modelClassOutput.toFile().readText().trim()
    val buildersDir = outputDir.resolve("builders")
    val builderPts = if (buildersDir.toFile().isDirectory) {
      buildersDir.toFile().listFiles { f -> f.extension == "pt" }
        ?.associate { it.nameWithoutExtension to it.toPath() } ?: emptyMap()
    } else emptyMap()

    val federateConfig = if (extractConfig && configOutput.toFile().exists()) {
      FederateConfigJson.parse(configOutput)
    } else null

    log.debug(
      "Compiled model: class={}, output={}, builders={}, config={}",
      modelClass,
      modelPtOutput,
      builderPts.keys,
      federateConfig != null
    )
    return CompileResult(modelPtOutput, modelClass, builderPts, federateConfig)
  }

  private fun extractCompiler(targetDir: Path): Path {
    val target = targetDir.resolve("compile_plan.py")
    target.toFile().writeText(compilerScript)
    targetDir.resolve("builder_template.py.tmpl").toFile().writeText(builderTemplate)
    targetDir.resolve("ifed.py").toFile().writeText(ifedModule)
    return target
  }
}
