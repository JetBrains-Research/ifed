package org.jetbrains.ifed.tool

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class SimulationPytorchVenvTest {
  @TempDir
  lateinit var directory: Path

  @Test
  fun `parallel simulators leave the linked interpreter and packages intact`() = runTest {
    val target = directory.resolve("shared").createDirectories()
    val python = target.resolve("bin").createDirectories().resolve("python")
    python.writeText("test interpreter")
    assertTrue(python.toFile().setExecutable(true))
    val packages = target.resolve("packages.txt").apply { writeText("repo-built SDK") }
    val link = Files.createSymbolicLink(directory.resolve("executor"), target)

    List(4) { async(Dispatchers.Default) { prepareSimulationPytorchVenv(link) } }.awaitAll()

    assertEquals(target, Files.readSymbolicLink(link))
    assertEquals("test interpreter", python.readText())
    assertEquals("repo-built SDK", packages.readText())
  }

  @Test
  fun `a broken linked environment fails without trying to rebuild it`() = runTest {
    val target = directory.resolve("missing")
    val link = Files.createSymbolicLink(directory.resolve("executor"), target)

    val error = assertFailsWith<IllegalArgumentException> { prepareSimulationPytorchVenv(link) }

    assertTrue(error.message!!.contains("no executable Python interpreter"))
    assertEquals(target, Files.readSymbolicLink(link))
    assertTrue(Files.notExists(target))
  }
}
