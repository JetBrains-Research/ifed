package org.jetbrains.ifed.engine.pytorch.common

import java.nio.file.Path
import kotlin.io.path.isDirectory

// todo: should be moved to ifed
object PytorchPaths {
  val IFED_PYTORCH_HOME: Path? = System.getProperty("user.home")?.let { Path.of(it, ".ifed", "pytorch") }
  val VENV_DIR: Path? = IFED_PYTORCH_HOME?.resolve("venv")?.takeIf { it.isDirectory() }
}
