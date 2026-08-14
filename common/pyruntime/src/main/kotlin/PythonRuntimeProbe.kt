package org.jetbrains.ifed.common.pyruntime

import org.slf4j.LoggerFactory
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.exists
import kotlin.io.path.isDirectory

/**
 * Resolved Python runtime metadata for an embedded CPython server bridge.
 *
 * The server bridge dylib is built without baked-in libpython linkage; the libpython
 * binary is resolved at runtime by introspecting a venv's interpreter. This decouples
 * the build host's Python framework path from the deployment host's actual Python.
 *
 * @property basePrefix `sys.base_prefix` of the venv's interpreter — the Python
 *           installation root (e.g. `/Library/Frameworks/Python.framework/Versions/3.13`).
 * @property libpython Absolute path to the libpython shared library (.dylib / .so).
 * @property extraReadablePaths Filesystem paths the sandbox must allow read access to
 *           in order for `dlopen(libpython)` to succeed (libpython parent dir, plus
 *           framework root on macOS).
 */
data class PythonRuntime(
  val basePrefix: Path,
  val libpython: Path,
  val extraReadablePaths: List<Path>,
  /** Interpreter `major.minor`, e.g. `3.13`. */
  val version: String,
)

/**
 * Probes a Python venv to discover the interpreter's `sys.base_prefix` and the
 * absolute path of its libpython. Used by embedded-CPython server bridges to set
 * `IFED_LIBPYTHON_PATH` for sandbox workers and to extend the sandbox's readable
 * paths with libpython's parent directories.
 */
object PythonRuntimeProbe {
  private val log = LoggerFactory.getLogger(PythonRuntimeProbe::class.java)

  private val PROBE_SCRIPT = """
    import sys, sysconfig
    print(sys.base_prefix)
    print(sysconfig.get_config_var('LIBDIR') or '')
    print(sysconfig.get_config_var('INSTSONAME') or sysconfig.get_config_var('LDLIBRARY') or '')
    print(sysconfig.get_config_var('PYTHONFRAMEWORK') or '')
    print(sysconfig.get_config_var('PYTHONFRAMEWORKPREFIX') or '')
    print(sysconfig.get_config_var('VERSION') or '')
  """.trimIndent()

  fun probe(venvDir: Path): PythonRuntime {
    require(venvDir.isDirectory()) { "venvDir is not a directory: $venvDir" }
    val python3 = venvDir.resolve("bin/python3")
    require(python3.exists()) { "Python interpreter not found in venv: $python3" }

    val process = ProcessBuilder(python3.toString(), "-c", PROBE_SCRIPT)
      .redirectErrorStream(true)
      .start()
    if (!process.waitFor(30, TimeUnit.SECONDS)) {
      process.destroyForcibly()
      throw IllegalStateException("venv Python runtime probe timed out after 30s ($python3)")
    }
    val output = process.inputStream.bufferedReader().readText()
    val exitCode = process.exitValue()
    if (exitCode != 0) {
      throw IllegalStateException(
        "Failed to probe venv Python runtime ($python3, exit=$exitCode):\n$output"
      )
    }

    val lines = output.lines().map { it.trim() }
    if (lines.size < 6) {
      throw IllegalStateException(
        "Unexpected output from venv Python probe (expected 6 lines, got ${lines.size}):\n$output"
      )
    }
    val basePrefixStr = lines[0]
    val libDir = lines[1]
    val libName = lines[2]
    val pyFramework = lines[3]
    val pyFrameworkPrefix = lines[4]
    val pyVersion = lines[5]

    if (basePrefixStr.isEmpty()) {
      throw IllegalStateException("Venv Python probe did not return sys.base_prefix:\n$output")
    }
    val basePrefix = Path.of(basePrefixStr)

    val libpython: Path
    val extraReadable = mutableListOf<Path>()
    if (pyFramework.isNotEmpty() && pyFrameworkPrefix.isNotEmpty() && pyVersion.isNotEmpty()) {
      // macOS framework layout:
      //   <PYTHONFRAMEWORKPREFIX>/<framework>.framework/Versions/<VERSION>/<framework>
      val frameworkRoot = Path.of(pyFrameworkPrefix).resolve("$pyFramework.framework")
      libpython = frameworkRoot
        .resolve("Versions")
        .resolve(pyVersion)
        .resolve(pyFramework)
      extraReadable.add(frameworkRoot)
    } else {
      if (libDir.isEmpty() || libName.isEmpty()) {
        throw IllegalStateException(
          "Venv Python probe did not return LIBDIR/LDLIBRARY/INSTSONAME (libDir='$libDir', libName='$libName'):\n$output"
        )
      }
      libpython = Path.of(libDir).resolve(libName)
    }
    extraReadable.add(libpython.parent)

    log.info("Probed venv Python runtime: basePrefix={}, libpython={}", basePrefix, libpython)
    return PythonRuntime(
      basePrefix = basePrefix,
      libpython = libpython,
      extraReadablePaths = extraReadable.toList(),
      version = pyVersion,
    )
  }
}
