package org.jetbrains.ifed.engine.sandbox.isolation.macos

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertContains
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MacOsProcessIsolationTest {
  @Test
  fun setupCreatesProfileAndCloseDeletesIt(@TempDir tempDir: Path) {
    val isolation = createIsolation(tempDir)

    isolation.setup()
    val profilePath = extractProfilePath(isolation)
    assertTrue(Files.exists(profilePath))
    assertTrue(Files.size(profilePath) > 0)

    isolation.close()
    assertFalse(Files.exists(profilePath))
  }

  @Test
  fun wrapCommandInjectsResourceLimits(@TempDir tempDir: Path) {
    val isolation = createIsolation(tempDir, memoryLimit = "2g", cpuLimit = 4)

    isolation.setup()
    val command = isolation.wrapCommand(listOf("java", "-jar", "worker.jar"))

    assertContains(command, "-Xmx2g")
    assertContains(command, "-XX:ActiveProcessorCount=4")

    isolation.close()
  }

  private fun createIsolation(
    tempDir: Path,
    memoryLimit: String = "512m",
    cpuLimit: Int = 1,
  ): MacOsProcessIsolation {
    return MacOsProcessIsolation(
      memoryLimit = memoryLimit,
      cpuLimit = cpuLimit,
      readablePaths = listOf(tempDir),
      outputDir = tempDir.resolve("output"),
      socketDir = tempDir.resolve("socket"),
      javaHome = Path.of(System.getProperty("java.home")),
      canRunAsNobody = false,
    )
  }

  private fun extractProfilePath(isolation: MacOsProcessIsolation): Path {
    val cmd = isolation.wrapCommand(listOf("java"))
    return Path.of(cmd[cmd.indexOf("-f") + 1])
  }
}
