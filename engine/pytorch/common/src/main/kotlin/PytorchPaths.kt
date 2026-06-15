package org.jetbrains.ifed.engine.pytorch.common

import java.nio.file.Path

// ytodo: should be moved to tool dir
object PytorchPaths {
  val IFED_PYTORCH_HOME: Path
    get() = System.getProperty("ifed.pytorch.home")?.let { Path.of(it) }
      ?: Path.of(System.getProperty("user.home"), ".ifed", "pytorch")

  fun envRoot(): Path = IFED_PYTORCH_HOME.resolve("env")

  fun envDir(target: String): Path = envRoot().resolve(target)
}
