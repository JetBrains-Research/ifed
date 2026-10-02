package org.jetbrains.ifed.agent.core

import org.jetbrains.ifed.engine.api.common.ExecutionWarning

import org.jetbrains.ifed.common.std.deleteRecursivelyNoFollow
import java.nio.file.Files
import java.nio.file.Path

class TaskResult private constructor(internal val directory: Path) : AutoCloseable {
  var warnings: List<ExecutionWarning> = emptyList()
    internal set
  val path: Path = directory.resolve("output.state")

  override fun close() = deleteRecursivelyNoFollow(directory)

  companion object {
    internal fun create(workDir: Path): TaskResult {
      Files.createDirectories(workDir)
      return TaskResult(Files.createTempDirectory(workDir, "attempt-"))
    }
  }
}
