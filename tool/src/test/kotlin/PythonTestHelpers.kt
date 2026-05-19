package org.jetbrains.ifed.tool

import java.nio.file.Path

/** Path-to-Python-string-literal escape (backslashes + double quotes). */
internal fun pyEscape(p: Path): String =
  p.toString().replace("\\", "\\\\").replace("\"", "\\\"")

/** Scaffold a pytorch task at [taskDir] and return its venv python path. */
internal fun scaffoldAndGetPython(taskDir: Path): Path {
  ifed("task pytorch $taskDir")
  return taskDir.resolve(".venv/bin/python")
}

/**
 * Write [scriptContent] to a uniquely-named .py file in [workDir], drop any
 * [extraFiles] alongside, then run via [python]. Stdout+stderr merged.
 */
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

/**
 * Same as [runPython] — packages are installed in the venv, no extra files needed.
 * [anchor] kept for API compat.
 */
internal fun runPythonWithCompilePlan(
  python: Path,
  scriptContent: String,
  workDir: Path,
  anchor: Any,
): Pair<Int, String> {
  return runPython(python, scriptContent, workDir)
}
