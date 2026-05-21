package org.jetbrains.ifed.engine.pytorch.common

import java.nio.file.Path
import kotlin.io.path.isDirectory

// todo: should be moved to ifed
object PytorchPaths {
  val IFED_PYTORCH_HOME: Path
    get() = System.getProperty("ifed.pytorch.home")?.let { Path.of(it) }
      ?: Path.of(System.getProperty("user.home"), ".ifed", "pytorch")

  val VENV_DIR: Path get() = IFED_PYTORCH_HOME.resolve("venv")

  fun cacheRoot(): Path = IFED_PYTORCH_HOME.resolve("cache")

  fun cacheVenv(serverAlias: String): Path = cacheRoot().resolve(serverAlias)
}
