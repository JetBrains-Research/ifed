package org.jetbrains.ifed.engine.pytorch.common

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

// shared by the contract tests: walk up to the nearest settings.gradle.kts to reach repo-relative files
internal fun repoRoot(): Path {
  var dir: Path? = Paths.get("").toAbsolutePath()
  while (dir != null) {
    if (Files.exists(dir.resolve("settings.gradle.kts"))) return dir
    dir = dir.parent
  }
  error("repo root not found")
}
