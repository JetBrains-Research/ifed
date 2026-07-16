package org.jetbrains.ifed.engine.pytorch.server

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PytorchTaskEnvironmentTest {

  @TempDir
  lateinit var tmpDir: Path

  @Test
  fun `catalog pins the supported IFED Python runtime release`() {
    assertEquals(
      mapOf(
        "ifed_agent" to "4.0.0",
        "ifed_compiler" to "4.0.0",
        "ifed_native" to "4.0.0",
        "ifed_player" to "4.0.0",
        "ifed_sdk" to "4.0.0",
        "ifed_server" to "4.0.0",
      ),
      PytorchTaskEnvironment.catalog.filterKeys { it.startsWith("ifed_") },
    )
  }

  @Test
  fun `accepts PEP 440 equivalent catalog versions`() {
    val python = catalogPython(tmpDir.resolve("equivalent"), mapOf("jinja2" to "3.0.0"))

    assertTrue(PytorchTaskEnvironment.isProvisioned(python.parent.parent))
  }

  @Test
  fun `rejects a mismatched catalog runtime`() {
    val python = catalogPython(tmpDir.resolve("mismatch"), mapOf("numpy" to "2.4.3"))

    assertFalse(PytorchTaskEnvironment.isProvisioned(python.parent.parent))
  }

  private fun catalogPython(root: Path, versions: Map<String, String>): Path {
    val metadata = root.resolve("metadata")
    PytorchTaskEnvironment.catalog.forEach { (name, catalogVersion) ->
      val installedVersion = versions[name] ?: catalogVersion
      metadata.resolve("$name-$installedVersion.dist-info").createDirectories()
        .resolve("METADATA")
        .writeText("Metadata-Version: 2.1\nName: $name\nVersion: $installedVersion\n")
    }

    val python = root.resolve("venv/bin/python")
    python.parent.createDirectories()
    val testPython = Path.of(checkNotNull(System.getProperty("pytorch.test.venv"))).resolve("bin/python")
    python.writeText("#!/bin/sh\nPYTHONPATH='$metadata' exec '$testPython' \"\$@\"\n")
    check(python.toFile().setExecutable(true))
    return python
  }
}