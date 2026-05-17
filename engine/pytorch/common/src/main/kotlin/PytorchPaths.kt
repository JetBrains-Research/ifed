package org.jetbrains.ifed.engine.pytorch.common

import java.nio.file.Path
import kotlin.io.path.isDirectory

// todo: should be moved to ifed
object PytorchPaths {
  val IFED_PYTORCH_HOME: Path?
    get() = System.getProperty("ifed.pytorch.home")?.let { Path.of(it) }
      ?: System.getProperty("user.home")?.let { Path.of(it, ".ifed", "pytorch") }
  val VENV_DIR: Path?
    get() = IFED_PYTORCH_HOME?.resolve("venv")?.takeIf { it.isDirectory() }

  fun requirePytorchVenv(): Path =
    IFED_PYTORCH_HOME?.resolve("venv")
      ?: error("Could not resolve ~/.ifed/pytorch — user.home not set?")

  fun cacheRoot(): Path =
    IFED_PYTORCH_HOME?.resolve("cache")
      ?: error("Could not resolve ~/.ifed/pytorch — user.home not set?")

  fun cacheVenv(serverAlias: String): Path = cacheRoot().resolve(serverAlias)

  fun toolVenv(): Path =
    IFED_PYTORCH_HOME?.resolve("tool")
      ?: error("Could not resolve ~/.ifed/pytorch — user.home not set?")
}
