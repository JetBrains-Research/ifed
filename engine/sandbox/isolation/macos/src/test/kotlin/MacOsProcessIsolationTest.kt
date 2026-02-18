package org.jetbrains.ifed.engine.sandbox.isolation.macos

import org.jetbrains.ifed.engine.sandbox.common.WorkerPaths
import org.jetbrains.ifed.engine.sandbox.isolation.api.IsolationConfig
import org.jetbrains.ifed.engine.sandbox.isolation.api.ProcessIsolation
import org.jetbrains.ifed.engine.sandbox.isolation.factory.NobodyIsolationFactory
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.ExperimentalPathApi
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@EnabledOnOs(OS.MAC)
class MacOsProcessIsolationTest {
  private val workerId = System.currentTimeMillis().toString()
  private val paths = WorkerPaths(workerId)

  @BeforeEach
  fun setUp() {
    paths.create()
  }

  @OptIn(ExperimentalPathApi::class)
  @AfterEach
  fun tearDown() {
    paths.cleanup()
    paths.delete()
    paths.workDir.toFile().deleteRecursively()
  }

  @Test
  fun wrapCommandInjectsResourceLimits() {
    val isolation = createIsolation(memoryLimitMb = 2048, cpuLimit = 4)
    isolation.setup()
    isolation.use { isolation ->
      val command = isolation.javaCommand(listOf("-jar", "worker.jar"))
      assertContains(command, "-Xmx2048m")
      assertContains(command, "-XX:ActiveProcessorCount=4")
    }
  }

  @Test
  fun networkAccessBlocked() {
    val isolation = createIsolation()
    isolation.setup()
    isolation.use { isolation ->
      val result = runIsolated(isolation, "org.jetbrains.ifed.engine.sandbox.isolation.macos.TestNetworkAccess")
      assertContains(
        result.output,
        "NETWORK_BLOCKED",
        message = "Expected network to be blocked. Output: ${result.output}"
      )
    }
  }

  @Test
  fun writeToInputDirBlocked() {
    val isolation = createIsolation()
    isolation.setup()
    isolation.use { isolation ->
      val result = runIsolated(
        isolation,
        "org.jetbrains.ifed.engine.sandbox.isolation.macos.TestWriteToInputDir",
        paths.inputDir.toAbsolutePath().toString()
      )
      assertContains(
        result.output,
        "WRITE_BLOCKED",
        message = "Expected write to inputDir to be blocked. Output: ${result.output}"
      )
    }
  }

  @Test
  fun writeToOutputDirAllowed() {
    val isolation = createIsolation()
    isolation.setup()
    isolation.use { isolation ->
      val outputFile = paths.outputDir.resolve("result.txt").toAbsolutePath()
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
    }
  }

  @Test
  fun readInputAndWriteOutputSucceeds() {
    Files.writeString(paths.inputDir.resolve("input.txt"), "hello sandbox")

    val isolation = createIsolation()
    isolation.setup()
    isolation.use { isolation ->
      val inputFile = paths.inputDir.resolve("input.txt").toAbsolutePath()
      val outputFile = paths.outputDir.resolve("output.txt").toAbsolutePath()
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
    }
  }

  @Test
  fun subprocessBlocked() {
    val isolation = createIsolation()
    isolation.setup()
    isolation.use { isolation ->
      val result = runIsolated(isolation, "org.jetbrains.ifed.engine.sandbox.isolation.macos.TestSubprocessBlocked")
      assertContains(
        result.output,
        "SUBPROCESS_BLOCKED",
        message = "Expected subprocess to be blocked. Output: ${result.output}"
      )
    }
  }

  @Test
  fun symlinkInOutputDirBlocked() {
    val isolation = createIsolation()
    isolation.setup()
    isolation.use { isolation ->
      val result = runIsolated(
        isolation,
        "org.jetbrains.ifed.engine.sandbox.isolation.macos.TestSymlinkBlocked",
        paths.outputDir.toAbsolutePath().toString()
      )
      assertContains(
        result.output,
        "SYMLINK_BLOCKED",
        message = "Expected symlink creation to be blocked. Output: ${result.output}"
      )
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
    Files.writeString(paths.inputDir.resolve("input.txt"), "hello no-sudo sandbox")

    val isolation = createIsolation(nobody = false)
    isolation.setup()
    isolation.use { isolation ->
      val inputFile = paths.inputDir.resolve("input.txt").toAbsolutePath()
      val outputFile = paths.outputDir.resolve("output.txt").toAbsolutePath()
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
    }
  }

  private fun createIsolation(memoryLimitMb: Int = 512, cpuLimit: Int = 1, nobody: Boolean = true): ProcessIsolation {
    val classpaths = System.getProperty("java.class.path").split(":").map { Path.of(it) }
    val config = IsolationConfig(memoryLimitMb, cpuLimit, classpaths)
    val base = MacOsProcessIsolationFactory(config)
    return if (nobody) {
      NobodyIsolationFactory(base).create(workerId)
    } else base.create(workerId)
  }

  private fun runIsolated(isolation: ProcessIsolation, mainClass: String, vararg args: String): ProcessResult {
    val command = isolation.javaCommand(listOf("-cp", System.getProperty("java.class.path"), mainClass) + args.toList())
    val process = ProcessBuilder(command)
      .directory(paths.tmpDir.toFile())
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
