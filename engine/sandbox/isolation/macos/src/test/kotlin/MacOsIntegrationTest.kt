package org.jetbrains.ifed.engine.sandbox.isolation.macos

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MacOsIntegrationTest {

  @BeforeEach
  fun checkMacOs() {
    val os = System.getProperty("os.name").lowercase()
    assumeTrue(os.contains("mac") || os.contains("darwin"), "Skipping: not macOS")
  }

  @Test
  fun networkAccessBlocked(@TempDir tempDir: Path) {
    val isolation = createIsolation(tempDir)
    isolation.setup()
    try {
      val result = runIsolated(isolation, "org.jetbrains.ifed.engine.sandbox.isolation.macos.TestNetworkAccess")
      assertContains(result.output, "NETWORK_BLOCKED", message = "Expected network to be blocked. Output: ${result.output}")
    } finally {
      isolation.close()
    }
  }

  @Test
  fun writeToInputDirBlocked(@TempDir tempDir: Path) {
    val inputDir = tempDir.resolve("input")
    Files.createDirectories(inputDir)
    val isolation = createIsolation(tempDir, readablePaths = listOf(inputDir))
    isolation.setup()
    try {
      val result = runIsolated(
        isolation,
        "org.jetbrains.ifed.engine.sandbox.isolation.macos.TestWriteToInputDir",
        inputDir.toAbsolutePath().toString()
      )
      assertContains(result.output, "WRITE_BLOCKED", message = "Expected write to inputDir to be blocked. Output: ${result.output}")
    } finally {
      isolation.close()
    }
  }

  @Test
  fun writeToOutputDirAllowed(@TempDir tempDir: Path) {
    val outputDir = tempDir.resolve("output")
    Files.createDirectories(outputDir)
    val isolation = createIsolation(tempDir, outputDir = outputDir)
    isolation.setup()
    try {
      val outputFile = outputDir.resolve("result.txt").toAbsolutePath()
      val result = runIsolated(
        isolation,
        "org.jetbrains.ifed.engine.sandbox.isolation.macos.TestWriteToOutputDir",
        outputFile.toString()
      )
      assertContains(result.output, "WRITE_ALLOWED", message = "Expected write to outputDir to succeed. Output: ${result.output}")
      assertTrue(Files.exists(outputFile), "Output file should exist")
    } finally {
      isolation.close()
    }
  }

  @Test
  fun readInputAndWriteOutputSucceeds(@TempDir tempDir: Path) {
    val inputDir = tempDir.resolve("input")
    val outputDir = tempDir.resolve("output")
    Files.createDirectories(inputDir)
    Files.createDirectories(outputDir)
    Files.writeString(inputDir.resolve("input.txt"), "hello sandbox")

    val isolation = createIsolation(tempDir, outputDir = outputDir, readablePaths = listOf(inputDir))
    isolation.setup()
    try {
      val inputFile = inputDir.resolve("input.txt").toAbsolutePath()
      val outputFile = outputDir.resolve("output.txt").toAbsolutePath()
      val result = runIsolated(
        isolation,
        "org.jetbrains.ifed.engine.sandbox.isolation.macos.TestReadWriteHappyPath",
        inputFile.toString(),
        outputFile.toString()
      )
      assertContains(result.output, "SUCCESS", message = "Expected happy path to succeed. Output: ${result.output}")
      assertEquals(0, result.exitCode, "Expected exit code 0. Output: ${result.output}")
      assertTrue(Files.exists(outputFile), "Output file should exist")
      assertEquals("hello sandbox", Files.readString(outputFile))
    } finally {
      isolation.close()
    }
  }

  @Test
  fun subprocessBlocked(@TempDir tempDir: Path) {
    val isolation = createIsolation(tempDir)
    isolation.setup()
    try {
      val result = runIsolated(isolation, "org.jetbrains.ifed.engine.sandbox.isolation.macos.TestSubprocessBlocked")
      assertContains(result.output, "SUBPROCESS_BLOCKED", message = "Expected subprocess to be blocked. Output: ${result.output}")
    } finally {
      isolation.close()
    }
  }

  @Test
  fun symlinkInOutputDirBlocked(@TempDir tempDir: Path) {
    val outputDir = tempDir.resolve("output")
    Files.createDirectories(outputDir)
    val isolation = createIsolation(tempDir, outputDir = outputDir)
    isolation.setup()
    try {
      val result = runIsolated(
        isolation,
        "org.jetbrains.ifed.engine.sandbox.isolation.macos.TestSymlinkBlocked",
        outputDir.toAbsolutePath().toString()
      )
      assertContains(result.output, "SYMLINK_BLOCKED", message = "Expected symlink creation to be blocked. Output: ${result.output}")
    } finally {
      isolation.close()
    }
  }

  @Test
  fun readFromHomeDirectoryBlocked(@TempDir tempDir: Path) {
    val home = Path.of(System.getProperty("user.home"))
    val secretDir = home.resolve(".ifed-sandbox-test-${System.currentTimeMillis()}")
    Files.createDirectories(secretDir)
    val secretFile = secretDir.resolve("password.txt")
    Files.writeString(secretFile, "s3cret")

    val isolation = createIsolation(tempDir)
    isolation.setup()
    try {
      val result = runIsolated(
        isolation,
        "org.jetbrains.ifed.engine.sandbox.isolation.macos.TestReadFile",
        secretFile.toAbsolutePath().toString()
      )
      assertContains(result.output, "READ_BLOCKED", message = "Expected read from home dir to be blocked. Output: ${result.output}")
    } finally {
      isolation.close()
      secretDir.toFile().deleteRecursively()
    }
  }

  private fun classpathPaths(): List<Path> {
    return System.getProperty("java.class.path").split(":").map { Path.of(it) }
  }

  private fun createIsolation(
    tempDir: Path,
    outputDir: Path = tempDir.resolve("output"),
    readablePaths: List<Path> = emptyList(),
  ): MacOsProcessIsolation {
    return MacOsProcessIsolation(
      memoryLimit = "512m",
      cpuLimit = 1,
      readablePaths = classpathPaths() + readablePaths,
      outputDir = outputDir,
      socketDir = tempDir.resolve("socket"),
      javaHome = Path.of(System.getProperty("java.home")),
      canRunAsNobody = false,
    )
  }

  private fun runIsolated(isolation: MacOsProcessIsolation, mainClass: String, vararg extraArgs: String): ProcessResult {
    val baseCommand = mutableListOf(
      "java", "-cp", System.getProperty("java.class.path"),
      mainClass
    )
    baseCommand.addAll(extraArgs)

    val command = isolation.wrapCommand(baseCommand)

    val process = ProcessBuilder(command)
      .redirectErrorStream(true)
      .start()

    val output = process.inputStream.bufferedReader().readText()
    val finished = process.waitFor(15, TimeUnit.SECONDS)
    if (!finished) {
      process.destroyForcibly()
    }
    return ProcessResult(
      exitCode = if (finished) process.exitValue() else -1,
      output = output,
      timedOut = !finished,
    )
  }

  data class ProcessResult(val exitCode: Int, val output: String, val timedOut: Boolean)
}
