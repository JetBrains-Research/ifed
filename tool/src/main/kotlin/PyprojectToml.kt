package org.jetbrains.ifed.tool

import org.tomlj.Toml
import java.nio.file.Path
import kotlin.io.path.exists

/**
 * Read `[project] dependencies` (a list of PEP 508 specs) from a `pyproject.toml`.
 * Returns an empty list when the key is absent or the array is empty. Throws on
 * malformed TOML or non-string array entries.
 */
fun readPyprojectDependencies(pyprojectToml: Path): List<String> {
  require(pyprojectToml.exists()) { "pyproject.toml not found at $pyprojectToml" }
  val parsed = Toml.parse(pyprojectToml)
  if (parsed.hasErrors()) {
    val msg = parsed.errors().joinToString("\n") { it.toString() }
    error("Failed to parse $pyprojectToml:\n$msg")
  }
  val deps = parsed.getArray("project.dependencies") ?: return emptyList()
  return List(deps.size()) { i ->
    val v = deps.get(i)
    require(v is String) {
      "project.dependencies[$i] in $pyprojectToml must be a string, got ${v::class.java.simpleName}"
    }
    v
  }
}
