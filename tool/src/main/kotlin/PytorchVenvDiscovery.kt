package org.jetbrains.ifed.tool

import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.isDirectory

/**
 * Walks up from [taskDir] looking for a `.venv` directory whose `bin/python`
 * exists. Stops walking as soon as the current directory contains a
 * `pyproject.toml` (the project-root boundary): once a project is identified,
 * we never escape it. Returns the resolved venv path, or null if none found
 * within the project.
 *
 * The order at each level is: check `.venv` first, then check the project-root
 * boundary, then ascend. So a directory that contains BOTH `.venv` and
 * `pyproject.toml` correctly returns its `.venv`.
 *
 * If no `pyproject.toml` is ever encountered, the walk continues to the
 * filesystem root and returns null — the caller should error out and ask the
 * user to run `ifed task init`.
 */
fun findPytorchVenv(taskDir: Path): Path? {
  var current: Path? = taskDir.toAbsolutePath().normalize()
  while (current != null) {
    val candidate = current.resolve(".venv")
    if (candidate.isDirectory() && candidate.resolve("bin/python").exists()) {
      return candidate
    }
    if (current.resolve("pyproject.toml").exists()) {
      return null
    }
    current = current.parent
  }
  return null
}
