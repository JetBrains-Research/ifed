package org.jetbrains.ifed.engine.pytorch.common

import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.exists

object PytorchRuntime {
  /** Catalog key for the interpreter `major.minor` the executor runs. */
  const val PYTHON = "python"

  /** Catalog key for the torch `major.minor` the executor runs. */
  const val TORCH = "torch"

  /** Catalog key for the ifed-server-abi version the executor loads plans through. */
  const val ABI = "abi"

  /**
   * The venv's torch `major.minor`, read from the interpreter rather than a declared pin.
   *
   * A pin says what was asked for; this says what is installed, and the two can differ.
   * Patch level is dropped: TorchScript compatibility tracks the minor.
   */
  fun torchVersion(venvDir: Path): String =
    probe(venvDir, "torch", "import torch; print(torch.__version__)")
      .split(".").take(2).joinToString(".")

  /**
   * The venv's installed ifed-server-abi version, reported whole. Compatibility is keyed on
   * major, so the comparison is the caller's to make.
   */
  fun abiVersion(venvDir: Path): String =
    probe(venvDir, "ifed-server-abi", "import ifed_server_abi as a; print(a.abi_tag())")

  private fun probe(venvDir: Path, what: String, script: String): String {
    val python = venvDir.resolve("bin/python3")
    require(python.exists()) { "Python interpreter not found in venv: $python" }
    val process = ProcessBuilder(python.toString(), "-c", script).redirectErrorStream(true).start()
    val output = process.inputStream.bufferedReader().readText().trim()
    if (!process.waitFor(60, TimeUnit.SECONDS)) {
      process.destroyForcibly()
      throw IllegalStateException("$what version probe timed out after 60s ($python)")
    }
    check(process.exitValue() == 0) {
      "Failed to read $what version from $venvDir (exit=${process.exitValue()}):\n$output"
    }
    return output.lines().last()
  }
}
