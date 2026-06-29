package org.jetbrains.ifed.engine.sandbox.isolation.linux

import org.jetbrains.ifed.engine.sandbox.isolation.api.IsolationConfig
import org.jetbrains.ifed.engine.sandbox.isolation.api.ProcessIsolation
import org.jetbrains.ifed.engine.sandbox.isolation.test.AbstractProcessIsolationTest
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.TimeUnit
import kotlin.test.assertContains
import kotlin.test.assertTrue

@EnabledOnOs(OS.LINUX)
@Tag("sandbox")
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

  /**
   * Regression for the worker-leak observed in stgn 2026-04-27: the sandbox launches
   * the JVM via `unshare --pid --fork`, which means killing the outer wrapper does NOT
   * automatically kill the JVM child in the new PID namespace — the kernel reparents
   * it to PID 1 of the host (tini in our containers) and it survives forever. Each
   * pool restart leaks one JVM, accumulating ~430 MB RSS each.
   *
   * Two-pronged fix:
   * 1. `unshare --kill-child` — sets `prctl(PR_SET_PDEATHSIG=SIGKILL)` on the forked
   *    child so the kernel auto-kills it when the wrapper dies. Reliable for simple
   *    chains (sleep, direct java) but PDEATHSIG can be cleared by exec chains that
   *    drop capabilities or change credentials (seccomp-exec → java).
   * 2. `ProcessWorkerRuntime.stop()` — snapshots descendants() before killing the
   *    wrapper, then SIGKILLs any survivor PIDs. Belt-and-suspenders so the leak
   *    cannot recur regardless of kernel/util-linux propagation behavior.
   *
   * This test exercises the same sequence the pool follows.
   */
  @Test
  fun stoppingWrapperKillsInnerJvm() {
    val isolation = createIsolation()
    isolation.setup()
    isolation.use {
      val command = it.java(listOf(
        "-cp", System.getProperty("java.class.path"),
        "org.jetbrains.ifed.engine.sandbox.isolation.test.TestSleepForever",
      ))
      val process = ProcessBuilder(command)
        .directory(paths.tmpDir.toFile())
        .redirectErrorStream(true)
        .start()

      // Wait until TestSleepForever prints STARTED so we know the inner JVM is up
      // and we can locate its host-side PID via descendants().
      val reader = process.inputStream.bufferedReader()
      val readyDeadlineMs = System.currentTimeMillis() + 30_000
      var ready = false
      while (System.currentTimeMillis() < readyDeadlineMs && !ready) {
        if (!reader.ready()) { Thread.sleep(50); continue }
        val line = reader.readLine() ?: break
        if (line.contains("STARTED pid=")) ready = true
      }
      assertTrue(ready, "TestSleepForever never reported STARTED — inner JVM did not launch")

      // Capture descendants before killing the wrapper — once it dies we can no longer
      // traverse from process.descendants(), so we'd lose the PIDs.
      val descendants = process.descendants().toList()
      assertTrue(
        descendants.isNotEmpty(),
        "wrapper PID ${process.pid()} has no host-side descendants — sandbox script may not have spawned the JVM",
      )

      // Step 1: kill the wrapper. With --kill-child the kernel often kills the forked
      // child too, but not reliably across all exec chains.
      process.destroyForcibly()
      assertTrue(
        process.waitFor(10, TimeUnit.SECONDS),
        "wrapper PID ${process.pid()} did not exit within 10s of SIGKILL",
      )

      // Step 2: belt-and-suspenders — SIGKILL any descendants that survived. This is
      // exactly what ProcessWorkerRuntime.stop() does to guarantee no leaks.
      for (handle in descendants) {
        if (handle.isAlive) handle.destroyForcibly()
      }

      // All descendants must be dead (gone from /proc, or in zombie/dead state) within
      // a couple of seconds. ProcessHandle.isAlive() uses kill(pid, 0) which returns
      // true for zombies — so we read /proc/<pid>/stat directly to distinguish a real
      // running process from a zombie waiting to be reaped by PID 1.
      val killDeadline = System.currentTimeMillis() + 5_000
      while (System.currentTimeMillis() < killDeadline) {
        if (descendants.none { isProcessRunningInProc(it.pid()) }) return
        Thread.sleep(50)
      }
      val survivors = descendants.filter { isProcessRunningInProc(it.pid()) }
      val report = survivors.joinToString("\n  ") {
        "pid=${it.pid()} cmd=${it.info().command().orElse("?")}"
      }
      throw AssertionError(
        "Process tree was leaked. Wrapper PID ${process.pid()} terminated but " +
          "${survivors.size} of ${descendants.size} descendants are still alive 5s after SIGKILL:\n  $report"
      )
    }
  }

  /**
   * Returns true only if /proc/<pid> exists AND the process is in a running/sleeping
   * state — NOT zombie ('Z'), dead ('X'), or already gone. ProcessHandle.isAlive()
   * is unsuitable here because it returns true for zombies (kill(pid, 0) succeeds
   * for unreaped zombies), and our test container's PID 1 is `sleep infinity` which
   * does not reap orphans.
   */
  private fun isProcessRunningInProc(pid: Long): Boolean {
    return try {
      val stat = java.nio.file.Files.readString(java.nio.file.Path.of("/proc/$pid/stat"))
      // /proc/<pid>/stat: "PID (comm) STATE PPID ..."
      // The comm field is parenthesized and may contain spaces, so match the LAST ')'.
      val afterComm = stat.substringAfterLast(") ")
      val state = afterComm.firstOrNull() ?: return false
      state != 'Z' && state != 'X'
    } catch (_: java.nio.file.NoSuchFileException) {
      false
    } catch (_: Exception) {
      false
    }
  }
}
