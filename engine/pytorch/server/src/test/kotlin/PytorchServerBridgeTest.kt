package org.jetbrains.ifed.engine.pytorch.server

import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.common.pyruntime.PythonRuntimeProbe
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertFailsWith

@Tag("pytorch")
class PytorchServerBridgeTest {
  companion object {
    val venvDir: Path = Path.of(requireNotNull(System.getProperty("pytorch.test.venv")))

    @JvmStatic
    @BeforeAll
    fun setup() = runTest {
      // Probe the test venv to obtain the libpython path and pass it explicitly.
      // This is required on macOS where libpytorch_bridge is built without baked-in
      // libpython linkage (-undefined dynamic_lookup). Without explicit preloading,
      // Python symbols are unresolved at dlopen time and the bridge will segfault or
      // fail to initialize. On Linux the auto-glob fallback in python_embed.cpp still
      // kicks in, but passing the path explicitly is harmless and more robust.
      val runtime = PythonRuntimeProbe.probe(venvDir)
      PytorchServerBridge.pythonHome = runtime.basePrefix.toString()
      PytorchServerBridge.setup(libpythonPath = runtime.libpython.toString())
    }
  }

  private fun bridge() = PytorchServerBridge(venvDir)

  @Test
  fun `runPhase with invalid phase throws RuntimeException`(@TempDir tempDir: Path) = runTest {
    val serverPy = tempDir.resolve("server.py")
    Files.writeString(
      serverPy,
      """
def init(dir):
    return {}

def prepare(server_state):
    return {}, {}

def aggregate(agent_states):
    return {}

def finalize(aggr_state, inter_state):
    return {}
      """.trimIndent(),
    )

    assertFailsWith<RuntimeException> {
      bridge().runPhase("invalid_phase", serverPy.toString(), "{}")
    }
  }

  @Test
  fun `runPhase with nonexistent server_py throws RuntimeException`(@TempDir tempDir: Path) = runTest {
    val nonexistentPath = tempDir.resolve("does_not_exist.py").toString()

    assertFailsWith<RuntimeException> {
      bridge().runPhase("init", nonexistentPath, "{\"server_state_path\":\"/tmp/test\"}")
    }
  }
}
