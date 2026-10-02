package org.jetbrains.ifed.engine.pytorch.agent

import kotlinx.coroutines.runBlocking
import org.jetbrains.ifed.engine.api.common.ExecutionFailure
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.Properties
import java.util.function.Consumer
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue

class NativeCompatibilityTest {
  private val expected = Properties().apply {
    requireNotNull(NativeCompatibilityTest::class.java.getResourceAsStream("/pytorch-native-abi.properties")).use { load(it) }
  }

  @Test
  fun `matching native metadata is accepted`() {
    NativeCompatibility.verify({ expected.getProperty("abi") }, { expected.getProperty("torch") })
  }

  @Test
  fun `wrong ABI stops before further native calls`() {
    val error = assertFailsWith<IllegalStateException> {
      NativeCompatibility.verify({ "old-abi" }, { error("must not call incompatible library") })
    }
    assertTrue(error.message!!.contains("Incompatible IFED native ABI"))
  }

  @Test
  fun `missing native entrypoint is explained`() {
    val error = assertFailsWith<IllegalStateException> {
      NativeCompatibility.verify({ throw UnsatisfiedLinkError("abi") }, { "unused" })
    }
    assertTrue(error.message!!.contains("missing required ABI exports"))
    assertTrue(error.cause is UnsatisfiedLinkError)
  }

  @Test
  fun `wrong PyTorch version is rejected`() {
    val error = assertFailsWith<IllegalStateException> {
      NativeCompatibility.verify({ expected.getProperty("abi") }, { "1.0.0" })
    }
    assertTrue(error.message!!.contains("Incompatible native PyTorch version"))
  }

  @Test
  @Tag("pytorch")
  fun `actual JNI library passes compatibility checks and reaches training`(@TempDir dir: Path) = runBlocking<Unit> {
    val bridge = LibtorchBridge.create(Path.of(requireNotNull(System.getProperty("pytorch.agent.bridge.path"))))
    assertFailsWith<ExecutionFailure> {
      bridge.train(dir.resolve("missing-model").toString(), dir.resolve("config").toString(),
        dir.resolve("state").toString(), dir.resolve("dataset").toString(), dir.resolve("output").toString())
    }
  }

  @Test
  @Tag("pytorch")
  fun `JNI preserves callback exceptions and clears the observer before the next call`(@TempDir dir: Path) = runBlocking<Unit> {
    val bridge = LibtorchBridge.create(Path.of(requireNotNull(System.getProperty("pytorch.agent.bridge.path"))))
    val path = dir.resolve("missing").toString()
    val failure = IllegalStateException("callback failed")
    var callbacks = 0
    val caught = assertFailsWith<IllegalStateException> {
      NativeBridge.train(path, path, path, path, path, "cpu", false, Consumer {
        callbacks++
        throw failure
      })
    }
    assertSame(failure, caught)
    assertEquals(1, callbacks)
    assertFailsWith<ExecutionFailure> { bridge.train(path, path, path, path, path) }
    assertEquals(1, callbacks)
    assertFailsWith<IllegalArgumentException> {
      NativeBridge.train(null, path, path, path, path, "cpu", false, Consumer {})
    }
  }
}
