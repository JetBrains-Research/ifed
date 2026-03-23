package org.jetbrains.ifed.engine.pytorch.server

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertFailsWith

class PytorchServerBridgeTest {
  companion object {
    val venvDir: Path = Path.of(requireNotNull(System.getProperty("pytorch.test.venv")))

    @JvmStatic
    @BeforeAll
    fun setup() = runTest {
      PytorchServerBridge.setup()
    }
  }

  private fun bridge() = PytorchServerBridge(venvDir)

  @Test
  fun `runPhase with invalid phase throws RuntimeException`(@TempDir tempDir: Path) = runTest {
    val serverPy = tempDir.resolve("server.py")
    Files.writeString(
      serverPy,
      """
def init():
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
