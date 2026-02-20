package org.jetbrains.ifed.engine.sandbox.isolation.linux

import org.jetbrains.ifed.engine.sandbox.common.WorkerPaths
import org.jetbrains.ifed.engine.sandbox.isolation.api.IsolationConfig
import org.jetbrains.ifed.engine.sandbox.isolation.api.ProcessIsolation
import org.junit.jupiter.api.*
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@EnabledOnOs(OS.LINUX)
class LinuxProcessIsolationTest {
  companion object {
    val defaultClasspath = System.getProperty("java.class.path").split(File.pathSeparator).map { Path.of(it) }
    val defaultFactory = LinuxProcessIsolationFactory(IsolationConfig(512, 1, defaultClasspath))

    @AfterAll
    @JvmStatic
    fun closeFactories() {
      defaultFactory.close()
    }
  }

  private val workerId = System.currentTimeMillis().toString()
  private val paths = WorkerPaths(workerId)

  @BeforeEach
  fun setUp() {
    paths.create()
  }

  @AfterEach
  fun tearDown() {
    paths.cleanup()
    paths.delete()
  }

  @Test
  fun wrapCommandInjectsResourceLimits() {
    val factory = LinuxProcessIsolationFactory(IsolationConfig(memoryLimitMb = 2048, cpuLimit = 4, defaultClasspath))
    factory.use {
      val isolation = it.create(workerId)
      isolation.setup()
      isolation.use { isolation ->
        val command = isolation.java(listOf("-jar", "worker.jar"))
        assertContains(command, "-Xmx2048m")
        assertContains(command, "-XX:ActiveProcessorCount=4")
      }
    }
  }

  @Test
  fun networkAccessBlocked() {
    val isolation = defaultFactory.create(workerId)
    isolation.setup()
    isolation.use { isolation ->
      val result = runIsolated(isolation, "org.jetbrains.ifed.engine.sandbox.isolation.test.TestNetworkAccess")
      assertContains(
        result.output,
        "NETWORK_BLOCKED",
        message = "Expected network to be blocked. Output: ${result.output}"
      )
    }
  }

  @Test
  fun writeToInputDirBlocked() {
    val isolation = defaultFactory.create(workerId)
    isolation.setup()
    isolation.use { isolation ->
      val result = runIsolated(
        isolation,
        "org.jetbrains.ifed.engine.sandbox.isolation.test.TestWriteToInputDir",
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
    val isolation = defaultFactory.create(workerId)
    isolation.setup()
    isolation.use { isolation ->
      val outputFile = paths.outputDir.resolve("result.txt").toAbsolutePath()
      val result = runIsolated(
        isolation,
        "org.jetbrains.ifed.engine.sandbox.isolation.test.TestWriteToOutputDir",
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
    val isolation = defaultFactory.create(workerId)
    isolation.setup()
    isolation.use { isolation ->
      val inputFile = paths.inputDir.resolve("input.txt").toAbsolutePath()
      val outputFile = paths.outputDir.resolve("output.txt").toAbsolutePath()
      val result = runIsolated(
        isolation,
        "org.jetbrains.ifed.engine.sandbox.isolation.test.TestReadWriteHappyPath",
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
    val isolation = defaultFactory.create(workerId)
    isolation.setup()
    isolation.use { isolation ->
      val result = runIsolated(isolation, "org.jetbrains.ifed.engine.sandbox.isolation.test.TestSubprocessBlocked")
      assertContains(
        result.output,
        "SUBPROCESS_BLOCKED",
        message = "Expected subprocess to be blocked. Output: ${result.output}"
      )
    }
  }

  @Test
  fun symlinkInOutputDirBlocked() {
    Assumptions.assumeTrue(
      ProcessBuilder("sh", "-c", "command -v cc").start().waitFor() == 0,
      "C compiler not available — seccomp helper cannot be built"
    )
    val isolation = defaultFactory.create(workerId)
    isolation.setup()
    isolation.use { isolation ->
      val result = runIsolated(
        isolation,
        "org.jetbrains.ifed.engine.sandbox.isolation.test.TestSymlinkBlocked",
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

    val isolation = defaultFactory.create(workerId)
    isolation.setup()
    try {
      isolation.use { isolation ->
        val result = runIsolated(
          isolation,
          "org.jetbrains.ifed.engine.sandbox.isolation.test.TestReadFile",
          secretFile.toAbsolutePath().toString()
        )
        assertContains(
          result.output,
          "READ_BLOCKED",
          message = "Expected read from home dir to be blocked. Output: ${result.output}"
        )
      }
    } finally {
      secretDir.toFile().deleteRecursively()
    }
  }

  private fun runIsolated(isolation: ProcessIsolation, mainClass: String, vararg args: String): ProcessResult {
    val command = isolation.java(listOf("-cp", System.getProperty("java.class.path"), mainClass) + args.toList())
    val process = ProcessBuilder(command)
      .directory(paths.tmpDir.toFile())
      .redirectErrorStream(true)
      .start()

    val output = process.inputStream.bufferedReader().readText()
    val finished = process.waitFor(30, TimeUnit.SECONDS)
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
