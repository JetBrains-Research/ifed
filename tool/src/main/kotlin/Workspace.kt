package org.jetbrains.ifed.tool

import org.jetbrains.ifed.engine.pytorch.common.Pyproject
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.readText

/**
 * Resolve the uv-workspace root for a task, or null when `--workspace` is not set.
 * Fails fast when the path is not a uv workspace or does not contain the task.
 */
fun resolveWorkspace(workspace: String?, taskDir: Path): Path? {
  if (workspace == null) return null
  val root = Path.of(workspace).toAbsolutePath().normalize()
  require(root.exists() && root.isDirectory()) {
    "Workspace '$workspace' does not exist or is not a directory"
  }
  val pyproject = root.resolve("pyproject.toml")
  require(pyproject.exists()) { "Workspace '$root' has no pyproject.toml" }
  require(Pyproject.hasWorkspaceTable(pyproject.readText())) {
    "Workspace '$root' pyproject.toml has no [tool.uv.workspace] table"
  }
  // Compare real paths so symlinked roots (e.g. /tmp -> /private/tmp) still match.
  val rootReal = root.toRealPath()
  val taskReal = taskDir.toAbsolutePath().toRealPath()
  require(taskReal.startsWith(rootReal)) { "Task directory '$taskReal' is not inside workspace '$rootReal'" }
  return rootReal
}
