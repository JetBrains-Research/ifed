package org.jetbrains.ifed.tool

import kotlinx.coroutines.runBlocking
import org.jetbrains.ifed.assigner.core.DependencyState
import org.jetbrains.ifed.assigner.core.DependencySourceException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest

class NativeBridgeReleaseRegistryTest {
  @TempDir lateinit var directory: Path

  private val state = DependencyState(
    os = "linux", arch = "x86_64", gpu = false, libc = "glibc",
    requestedVersions = mapOf("pytorch-agent-bridge" to "7c4b0c80"),
  )

  @Test
  fun `downloads and verifies matching release on demand`() = runBlocking {
    val payload = "bridge".toByteArray()
    val digest = MessageDigest.getInstance("SHA-256").digest(payload).joinToString("") { "%02x".format(it) }
    val requests = mutableListOf<String>()
    val registry = NativeBridgeReleaseRegistry(directory) { tag, name, destination ->
      requests += "$tag/$name"
      Files.write(destination, if (name.endsWith(".sha256")) digest.toByteArray() else payload)
    }

    val first = registry.resolve(state)
    assertEquals(digest, first.toInstall["pytorch-agent-bridge"]?.checksum)
    assertEquals("deps/pytorch-agent-bridge/7c4b0c80/linux-x86_64-cpu.tar.gz",
      first.toInstall["pytorch-agent-bridge"]?.path)
    registry.resolve(state)
    assertEquals(2, requests.size)
    assertEquals("native-bridge-v7c4b0c80/linux-x86_64-cpu.tar.gz", requests.first())
  }

  @Test
  fun `rejects a release with a wrong checksum`() {
    val registry = NativeBridgeReleaseRegistry(directory) { _, name, destination ->
      Files.writeString(destination, if (name.endsWith(".sha256")) "0".repeat(64) else "bridge")
    }
    assertThrows(DependencySourceException::class.java) { runBlocking { registry.resolve(state) } }
  }
}
