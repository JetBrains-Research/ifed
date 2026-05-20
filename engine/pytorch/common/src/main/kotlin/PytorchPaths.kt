package org.jetbrains.ifed.engine.pytorch.common

import java.nio.file.Path
import kotlin.io.path.isDirectory

// todo: should be moved to ifed
object PytorchPaths {
  val IFED_PYTORCH_HOME: Path?
    get() = System.getProperty("ifed.pytorch.home")?.let { Path.of(it) }
      ?: System.getProperty("user.home")?.let { Path.of(it, ".ifed", "pytorch") }
  val VENV_DIR: Path?
    get() {
      val home = IFED_PYTORCH_HOME ?: return null
      home.resolve("venv").takeIf { it.isDirectory() }?.let { return it }
      val cacheDir = home.resolve("cache")
      if (cacheDir.isDirectory()) {
        cacheDir.toFile().listFiles()?.firstOrNull { it.isDirectory && it.resolve("bin/python").exists() }
          ?.let { return it.toPath() }
      }
      return null
    }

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
