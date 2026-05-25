package org.jetbrains.ifed.engine.pytorch.server

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.ifed.common.std.Platform
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlin.io.path.exists

class PytorchServerBridge(private val venvDir: Path) {
  companion object {
    private val log = LoggerFactory.getLogger(PytorchServerBridge::class.java)

    suspend fun setup(libpythonPath: String? = System.getenv("IFED_LIBPYTHON_PATH")) {
      val osArch = Platform.native
        ?: throw IllegalStateException("Unsupported platform for pytorch bridge: ${Platform.os}-${Platform.arch}")

      val platform = osArch.id
      val ext = osArch.libExt
      val resourcePath = "/libpytorch_bridge-$platform.$ext"
      val stream = PytorchServerBridge::class.java.getResourceAsStream(resourcePath)
      if (stream == null) {
        log.warn("pytorch bridge native library not found on classpath: $resourcePath")
        return
      }

      withContext(Dispatchers.IO) {
        val tmpFile = Files.createTempFile("pytorch_bridge", ".$ext")
        tmpFile.toFile().deleteOnExit()
        stream.use { Files.copy(it, tmpFile, StandardCopyOption.REPLACE_EXISTING) }
        System.load(tmpFile.toString())
        log.info("Loaded pytorch bridge native library from $resourcePath")
        if (libpythonPath != null) {
          nativePreloadLibpython(libpythonPath)
          log.info("Preloaded libpython from $libpythonPath")
        }
      }
    }

    private const val runnerCode = "from ifed_server.phases import run_phase"

    // Supplied by the launcher (executor/Simulator/tests), which probes the venv
    // OUTSIDE the sandbox and sets PYTHONHOME. The bridge never probes — it cannot
    // spawn python3 once running inside the seccomp-locked worker.
    var pythonHome: String = System.getenv("PYTHONHOME") ?: ""

    @JvmStatic
    private external fun nativePreloadLibpython(path: String)

    @JvmStatic
    private external fun nativeRunPhase(
      phase: String, serverPyPath: String, contextJson: String,
      venvPath: String, runnerCode: String, pythonHome: String,
    )
  }

  init {
    check(venvDir.toString().isNotEmpty()) { "Python venv path not set" }
    check(venvDir.exists()) { "Python venv path does not exist: $venvDir" }
  }

  suspend fun runPhase(phase: String, serverPyPath: String, contextJson: String) = withContext(Dispatchers.IO) {
    nativeRunPhase(phase, serverPyPath, contextJson, venvDir.toString(), runnerCode, pythonHome)
  }
}
