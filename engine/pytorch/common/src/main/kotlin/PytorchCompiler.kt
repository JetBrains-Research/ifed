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

  data class CompileResult(
    val modelPt: Path,
    val modelClass: String,
  )

  /**
   * Compile plan.py into a TorchScript model.pt and extract the model class name.
   * If [exportWeights] is true, also exports initial model weights as safetensors.
   */
  fun compile(
    venvDir: Path,
    planPy: Path,
    outputDir: Path,
    exportWeights: Boolean = false,
  ): CompileResult {
    Files.createDirectories(outputDir)
    val compilePy = extractCompiler(outputDir)
    val python = venvDir.resolve("bin/python").toString()
    val modelPtOutput = outputDir.resolve("model.pt")
    val modelClassOutput = outputDir.resolve("model_class.txt")

    val command = mutableListOf(
      python, compilePy.toString(), planPy.toString(),
      modelPtOutput.toString(), modelClassOutput.toString(),
    )
    if (exportWeights) {
      command.add("--export-weights")
      command.add(outputDir.resolve("input_weights.safetensors").toString())
    }

    log.debug("Running compile_plan.py: {}", command)
    val process = ProcessBuilder(command)
      .redirectErrorStream(true)
      .start()
    val processOutput = process.inputStream.bufferedReader().readText()
    val exitCode = process.waitFor()
    if (exitCode != 0) {
      error("Plan compilation failed:\n$processOutput")
    }

    val modelClass = modelClassOutput.toFile().readText().trim()
    log.debug("Compiled model: class={}, output={}", modelClass, modelPtOutput)
    return CompileResult(modelPtOutput, modelClass)
  }

  private fun extractCompiler(targetDir: Path): Path {
    val target = targetDir.resolve("compile_plan.py")
    target.toFile().writeText(compilerScript)
    return target
  }
}
