package org.jetbrains.ifed.engine.sandbox.isolation.linux

import org.jetbrains.ifed.engine.sandbox.isolation.api.IsolationConfig
import org.jetbrains.ifed.engine.sandbox.isolation.api.ProcessIsolation
import org.jetbrains.ifed.engine.sandbox.isolation.test.AbstractProcessIsolationTest
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.TimeUnit
import kotlin.test.assertContains

@EnabledOnOs(OS.LINUX)
class LinuxProcessIsolationTest : AbstractProcessIsolationTest() {
  companion object {
    val defaultClasspath = System.getProperty("java.class.path").split(File.pathSeparator).map { Path.of(it) }
    val defaultFactory = LinuxProcessIsolationFactory(IsolationConfig(512, 1, defaultClasspath))

    /** Compiled once; used by namespace escape test. */
    private var cloneTestBinary: Path? = null

    @BeforeAll
    @JvmStatic
    fun compileTestHelpers() {
      cloneTestBinary = compileTestBinary()
    }

    @AfterAll
    @JvmStatic
    fun closeFactories() {
      defaultFactory.close()
      cloneTestBinary?.parent?.toFile()?.deleteRecursively()
    }

    private fun compileTestBinary(): Path {
      val name = "test-clone-ns"
      val source = LinuxProcessIsolationTest::class.java.getResourceAsStream("/$name.c")
        ?: error("$name.c not found on test classpath")
      val tmpDir = Files.createTempDirectory("ifed-test-")
      val srcPath = tmpDir.resolve("$name.c")
      val binPath = tmpDir.resolve(name)
      try {
        source.use { Files.copy(it, srcPath) }
        val process = ProcessBuilder("cc", "-O2", "-o", binPath.toString(), srcPath.toString())
          .redirectErrorStream(true)
          .start()
        val output = process.inputStream.bufferedReader().readText()
        val finished = process.waitFor(10, TimeUnit.SECONDS)
        if (!finished) {
          process.destroyForcibly()
          throw AssertionError("Compilation of $name.c timed out")
        }
        if (process.exitValue() != 0) {
          throw AssertionError("Compilation of $name.c failed (exit ${process.exitValue()}): $output")
        }
        Files.setPosixFilePermissions(binPath, PosixFilePermissions.fromString("rwx------"))
        Files.deleteIfExists(srcPath)
        return binPath
      } catch (e: Exception) {
        tmpDir.toFile().deleteRecursively()
        throw e
      }
    }
  }

  private var extraFactory: LinuxProcessIsolationFactory? = null

  override fun createIsolation(memoryLimitMb: Int, cpuLimit: Int): ProcessIsolation {
    if (memoryLimitMb != 512 || cpuLimit != 1) {
      val factory = LinuxProcessIsolationFactory(IsolationConfig(memoryLimitMb, cpuLimit, defaultClasspath))
      extraFactory = factory
      return factory.create(workerId)
    }
    return defaultFactory.create(workerId)
  }

  @AfterEach
  override fun tearDown() {
    super.tearDown()
    extraFactory?.close()
    extraFactory = null
  }

  /**
   * Verifies that clone(2) with namespace flags (CLONE_NEWUSER) is blocked
   * by the seccomp filter.  Without this, a sandboxed process running as
   * nobody could create a user namespace and gain root inside it.
   */
  @Test
  fun namespaceEscapeViaCloneBlocked() {
    val binary = cloneTestBinary ?: throw AssertionError("test-clone-ns binary not compiled")

    val isolation = createIsolation()
    isolation.setup()
    // Copy test binary to worker tmpDir (mounted with exec permissions in sandbox)
    val localBinary = paths.tmpDir.resolve("test-clone-ns")
    Files.copy(binary, localBinary)
    Files.setPosixFilePermissions(localBinary, PosixFilePermissions.fromString("rwx------"))

    isolation.use {
      val result = runIsolated(
        it,
        "org.jetbrains.ifed.engine.sandbox.isolation.test.TestNamespaceBlocked",
        localBinary.toAbsolutePath().toString()
      )
      assertContains(
        result.output,
        "NAMESPACE_BLOCKED",
        message = "Expected clone(CLONE_NEWUSER) to be blocked by seccomp. Output: ${result.output}"
      )
    }
  }
}
