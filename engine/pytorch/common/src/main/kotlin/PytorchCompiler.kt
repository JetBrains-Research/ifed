package org.jetbrains.ifed.engine.pytorch.common

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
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
  private val objectMapper = ObjectMapper().registerKotlinModule()

  data class CompileResult(
    val modelPt: Path,
    val modelClass: String,
    val builderPts: Map<String, Path>,
  )

  /**
   * Compile plan.py into a TorchScript model.pt and extract the model class name.
   * If [exportWeights] is true, also exports initial model weights as safetensors.
   * If [builders] is non-empty, also compiles builder functions to TorchScript .pt files.
   */
  fun compile(
    venvDir: Path,
    planPy: Path,
    outputDir: Path,
    exportWeights: Boolean = false,
    builders: Map<String, String> = emptyMap(),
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
    if (builders.isNotEmpty()) {
      command.add("--builders")
      command.add(objectMapper.writeValueAsString(builders))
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
    val builderPts = if (builders.isNotEmpty()) {
      val buildersDir = outputDir.resolve("builders")
      builders.keys.associateWith { name ->
        val pt = buildersDir.resolve("$name.pt")
        require(pt.toFile().exists()) { "Builder '$name' compilation produced no output at $pt" }
        pt
      }
    } else emptyMap()

    log.debug("Compiled model: class={}, output={}, builders={}", modelClass, modelPtOutput, builderPts.keys)
    return CompileResult(modelPtOutput, modelClass, builderPts)
  }

  private fun extractCompiler(targetDir: Path): Path {
    val target = targetDir.resolve("compile_plan.py")
    target.toFile().writeText(compilerScript)
    return target
  }
}
