package org.jetbrains.ifed.tool

import java.nio.file.Path
import java.nio.file.Files

internal fun pyEscape(p: Path): String =
  p.toString().replace("\\", "\\\\").replace("\"", "\\\"")

internal fun scaffoldAndGetPython(taskDir: Path): Path {
  ifed("task pytorch $taskDir")
  val venv = taskDir.resolve(".venv").toAbsolutePath().normalize()
  if (!venv.resolve("bin/python").toFile().exists()) {
    val testVenv = Path.of(
      requireNotNull(System.getProperty("pytorch.test.venv")) {
        "pytorch.test.venv system property not set; run via Gradle `:tool:test`"
      }
    )
    Files.createSymbolicLink(venv, testVenv)
  }
  return venv.resolve("bin/python")
}

internal fun runPython(
  python: Path,
  scriptContent: String,
  workDir: Path,
  extraFiles: Map<String, String> = emptyMap(),
): Pair<Int, String> {
  val scriptFile = workDir.resolve("_test_script_${System.nanoTime()}.py").toFile()
  scriptFile.writeText(scriptContent)
  extraFiles.forEach { (name, content) ->
    workDir.resolve(name).toFile().writeText(content)
  }
  val process = ProcessBuilder(python.toString(), scriptFile.absolutePath)
    .redirectErrorStream(true)
    .directory(workDir.toFile())
    .start()
  val output = process.inputStream.bufferedReader().readText()
  val exitCode = process.waitFor()
  return exitCode to output
}

internal fun runPythonWithCompilePlan(
  python: Path,
  scriptContent: String,
  workDir: Path,
  anchor: Any,
): Pair<Int, String> {
  return runPython(python, scriptContent, workDir)
}
