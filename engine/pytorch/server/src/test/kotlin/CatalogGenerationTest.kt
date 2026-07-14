package org.jetbrains.ifed.engine.pytorch.server

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class CatalogGenerationTest {
  // guards build-time generation: a broken processResources token subst would leave "@torch@" in the packaged catalog
  @Test
  fun `catalog torch pin is generated from versions json`() {
    val torch = PytorchTaskEnvironment.catalog["torch"] ?: error("torch missing from generated catalog")
    assertFalse(torch.contains("@"), "processResources left the @torch@ token unsubstituted: '$torch'")
    val versionsJson = repoRoot().resolve("engine/pytorch/contract/versions.json").toFile().readText()
    val expected = Regex(""""torch"\s*:\s*"([^"]+)"""").find(versionsJson)?.groupValues?.get(1)
      ?: error("torch missing in engine/pytorch/contract/versions.json")
    assertEquals(expected, torch, "generated catalog torch pin must equal engine/pytorch/contract/versions.json")
  }

  private fun repoRoot(): Path {
    var dir: Path? = Paths.get("").toAbsolutePath()
    while (dir != null) {
      if (Files.exists(dir.resolve("settings.gradle.kts"))) return dir
      dir = dir.parent
    }
    error("repo root not found")
  }
}
