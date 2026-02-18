package org.jetbrains.ifed.engine.sandbox.isolation.macos

import org.jetbrains.ifed.engine.sandbox.isolation.api.IsolationConfig
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@EnabledOnOs(OS.MAC)
class MacOsProcessIsolationTest {
  private val tempDir: Path = Path.of("/tmp/ifed-isolation-test-${System.currentTimeMillis()}")

  @BeforeEach
  fun setUp() {
    Files.createDirectories(tempDir)
  }

  @OptIn(ExperimentalPathApi::class)
  @AfterEach
  fun tearDown() {
    tempDir.deleteRecursively()
  }

  @Test
  fun setupCreatesProfileAndCloseDeletesIt() {
    val isolation = createIsolation(sudoAvailable = { false })
    isolation.setup()

    val profilePath = extractProfilePath(isolation)
    assertTrue(Files.exists(profilePath))
    assertTrue(Files.size(profilePath) > 0)

    isolation.close()
    assertFalse(Files.exists(profilePath))
  }

  @Test
  fun wrapCommandInjectsResourceLimits() {
    val isolation = createIsolation(memoryLimitMb = 2048, cpuLimit = 4, sudoAvailable = { false })
    isolation.setup()
    try {
      val command = isolation.wrapCommand(listOf("java", "-jar", "worker.jar"))
      assertContains(command, "-Xmx2048m")
      assertContains(command, "-XX:ActiveProcessorCount=4")
    } finally {
      isolation.close()
    }
  }

  @Test
  fun networkAccessBlocked() {
    val isolation = createIsolation()
    isolation.setup()
    try {
      val result = runIsolated(isolation, "org.jetbrains.ifed.engine.sandbox.isolation.macos.TestNetworkAccess")
      assertContains(
        result.output,
        "NETWORK_BLOCKED",
        message = "Expected network to be blocked. Output: ${result.output}"
      )
    } finally {
      isolation.close()
    }
  }

  @Test
  fun writeToInputDirBlocked() {
    val inputDir = tempDir.resolve("input")
    Files.createDirectories(inputDir)
    val isolation = createIsolation(readablePaths = listOf(inputDir))
    isolation.setup()
    try {
      val result = runIsolated(
        isolation,
        "org.jetbrains.ifed.engine.sandbox.isolation.macos.TestWriteToInputDir",
        inputDir.toAbsolutePath().toString()
      )
      assertContains(
        result.output,
        "WRITE_BLOCKED",
        message = "Expected write to inputDir to be blocked. Output: ${result.output}"
      )
    } finally {
      isolation.close()
    }
  }

  @Test
  fun writeToOutputDirAllowed() {
    val outputDir = tempDir.resolve("output")
    Files.createDirectories(outputDir)
    val isolation = createIsolation(outputDir = outputDir)
    isolation.setup()
    try {
      val outputFile = outputDir.resolve("result.txt").toAbsolutePath()
      val result = runIsolated(
        isolation,
        "org.jetbrains.ifed.engine.sandbox.isolation.macos.TestWriteToOutputDir",
        outputFile.toString()
      )
      assertContains(
        result.output,
        "WRITE_ALLOWED",
        message = "Expected write to outputDir to succeed. Output: ${result.output}"
      )
      assertTrue(Files.exists(outputFile), "Output file should exist")
    } finally {
      isolation.close()
    }
  }

  @Test
  fun readInputAndWriteOutputSucceeds() {
    val inputDir = tempDir.resolve("input")
    val outputDir = tempDir.resolve("output")
    Files.createDirectories(inputDir)
    Files.createDirectories(outputDir)
    Files.writeString(inputDir.resolve("input.txt"), "hello sandbox")

    val isolation = createIsolation(outputDir = outputDir, readablePaths = listOf(inputDir))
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
  fun subprocessBlocked() {
    val isolation = createIsolation()
    isolation.setup()
    try {
      val result = runIsolated(isolation, "org.jetbrains.ifed.engine.sandbox.isolation.macos.TestSubprocessBlocked")
      assertContains(
        result.output,
        "SUBPROCESS_BLOCKED",
        message = "Expected subprocess to be blocked. Output: ${result.output}"
      )
    } finally {
      isolation.close()
    }
  }

  @Test
  fun symlinkInOutputDirBlocked() {
    val outputDir = tempDir.resolve("output")
    Files.createDirectories(outputDir)
    val isolation = createIsolation(outputDir = outputDir)
    isolation.setup()
    try {
      val result = runIsolated(
        isolation,
        "org.jetbrains.ifed.engine.sandbox.isolation.macos.TestSymlinkBlocked",
        outputDir.toAbsolutePath().toString()
      )
      assertContains(
        result.output,
        "SYMLINK_BLOCKED",
        message = "Expected symlink creation to be blocked. Output: ${result.output}"
      )
    } finally {
      isolation.close()
    }
  }

  @Test
  fun readFromHomeDirectoryBlocked() {
    val home = Path.of(System.getProperty("user.home"))
    val secretDir = home.resolve(".ifed-sandbox-test-${System.currentTimeMillis()}")
    Files.createDirectories(secretDir)
    val secretFile = secretDir.resolve("password.txt")
    Files.writeString(secretFile, "s3cret")

    val isolation = createIsolation()
    isolation.setup()
    try {
      val result = runIsolated(
        isolation,
        "org.jetbrains.ifed.engine.sandbox.isolation.macos.TestReadFile",
        secretFile.toAbsolutePath().toString()
      )
      assertContains(
        result.output,
        "READ_BLOCKED",
        message = "Expected read from home dir to be blocked. Output: ${result.output}"
      )
    } finally {
      isolation.close()
      secretDir.toFile().deleteRecursively()
    }
  }

  @Test
  fun readInputAndWriteOutputSucceedsWithoutSudo() {
    val inputDir = tempDir.resolve("input")
    val outputDir = tempDir.resolve("output")
    Files.createDirectories(inputDir)
    Files.createDirectories(outputDir)
    Files.writeString(inputDir.resolve("input.txt"), "hello no-sudo sandbox")

    val isolation = createIsolation(outputDir = outputDir, readablePaths = listOf(inputDir), sudoAvailable = { false })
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
      assertContains(
        result.output,
        "SUCCESS",
        message = "Expected happy path to succeed without sudo. Output: ${result.output}"
      )
      assertEquals(0, result.exitCode, "Expected exit code 0. Output: ${result.output}")
      assertTrue(Files.exists(outputFile), "Output file should exist")
      assertEquals("hello no-sudo sandbox", Files.readString(outputFile))
    } finally {
      isolation.close()
    }
  }

  private fun classpathPaths(): List<Path> {
    return System.getProperty("java.class.path").split(":").map { Path.of(it) }
  }

  private fun createIsolation(
    outputDir: Path = tempDir.resolve("output"),
    readablePaths: List<Path> = emptyList(),
    writablePaths: List<Path> = emptyList(),
    memoryLimitMb: Int = 512,
    cpuLimit: Int = 1,
    sudoAvailable: () -> Boolean = MacOsProcessIsolation::probeSudo,
  ): MacOsProcessIsolation {
    val javaHome = Path.of(System.getProperty("java.home"))
    val socketDir = tempDir.resolve("socket")
    val workerTmpDir = socketDir.resolve("tmp")
    val config = IsolationConfig(
      memoryLimitMb = memoryLimitMb,
      cpuLimit = cpuLimit,
      readablePaths = listOf(
        javaHome,
        Path.of(System.getProperty("java.io.tmpdir")).parent,
        Path.of("/private/tmp"),
        Path.of("/System"),
        tempDir,
      ) + classpathPaths() + readablePaths,
      writablePaths = listOf(outputDir, socketDir, workerTmpDir) + writablePaths,
      executablePaths = listOf(javaHome.resolve("bin/java")),
    )
    return MacOsProcessIsolation(
      config = config,
      javaHome = javaHome,
      workerTmpDir = workerTmpDir,
      sudoAvailable = sudoAvailable,
    )
  }

  private fun extractProfilePath(isolation: MacOsProcessIsolation): Path {
    val cmd = isolation.wrapCommand(listOf("java"))
    return Path.of(cmd[cmd.indexOf("-f") + 1])
  }

  private fun runIsolated(
    isolation: MacOsProcessIsolation,
    mainClass: String,
    vararg extraArgs: String
  ): ProcessResult {
    val baseCommand = mutableListOf(
      "java", "-cp", System.getProperty("java.class.path"),
      mainClass
    )
    baseCommand.addAll(extraArgs)

    val command = isolation.wrapCommand(baseCommand)

    val process = ProcessBuilder(command)
      .directory(Path.of("/tmp").toFile())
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
