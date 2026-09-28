package org.jetbrains.ifed.engine.sandbox.pool

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import org.jetbrains.ifed.engine.api.server.LaunchConfig
import org.jetbrains.ifed.engine.sandbox.api.WorkerMemoryLimitException
import org.jetbrains.ifed.engine.sandbox.common.WorkerPaths
import org.jetbrains.ifed.engine.sandbox.isolation.api.ProcessIsolation
import org.jetbrains.ifed.engine.sandbox.isolation.api.ProcessIsolationFactory
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.assertNull
import kotlin.test.assertNotNull

/**
 * A worker that never writes its ready file and spawns a grandchild, mimicking the sandbox
 * wrapper -> JVM relationship: killing the wrapper does not necessarily kill the grandchild.
 */
private class StallingIsolation(private val pidFile: Path) : ProcessIsolation {
  var setupCalled = false
  var closeCalled = false

  override fun setup() {
    setupCalled = true
  }

  override fun java(args: List<String>): List<String> =
    listOf("/bin/sh", "-c", "sleep 300 & echo \$! > $pidFile; wait")

  override fun close() {
    closeCalled = true
  }
}

private class StallingIsolationFactory(private val pidFile: Path) : ProcessIsolationFactory {
  lateinit var isolation: StallingIsolation
  override fun create(workerId: String): ProcessIsolation = StallingIsolation(pidFile).also { isolation = it }
}

class ProcessWorkerRuntimeStartFailureTest {

  @Test
  fun `cancelling readiness kills the process and its descendants`(@TempDir tempDir: Path) = runBlocking {
    val pidFile = tempDir.resolve("child.pid")
    val factory = StallingIsolationFactory(pidFile)
    ProcessWorkerRuntime(
      ProcessWorkerRuntimeConfig(), Files.createFile(tempDir.resolve("worker.jar")), factory,
    ).use { runtime ->
      val startup = launch { runtime.start() }
      withTimeout(10_000) { while (!pidFile.exists() || pidFile.readText().isBlank()) delay(10) }
      val child = pidFile.readText().trim().toLong()
      startup.cancelAndJoin()
      assertFalse(runtime.alive())
      assertFalse(aliveWithin(child, Duration.ofSeconds(5)))
      assertTrue(factory.isolation.closeCalled)
      assertFalse(WorkerPaths(runtime.workerId).workDir.exists())
    }
  }

  @Test
  fun `OOM evidence survives cleanup and is reset for a new process`(@TempDir tempDir: Path) = runBlocking {
    var kills: Long? = null
    var injectOom = true
    val isolation = object : ProcessIsolation {
      override fun setup() { kills = 7 }
      override fun oomKillCount() = kills
      override fun java(args: List<String>): List<String> {
        if (injectOom) kills = 8
        return listOf("/bin/sh", "-c", "exit 137")
      }
      override fun close() { kills = null }
    }
    val runtime = ProcessWorkerRuntime(
      ProcessWorkerRuntimeConfig(), Files.createFile(tempDir.resolve("worker.jar")),
      object : ProcessIsolationFactory {
        override fun create(workerId: String) = isolation
      },
    )
    runtime.use {
      assertThrows<WorkerMemoryLimitException> { runtime.start() }
      assertNull(kills)
      assertNotNull(runtime.memoryFailure())
      injectOom = false
      val error = assertThrows<IllegalStateException> { runtime.start() }
      assertTrue(error.message.orEmpty().contains("exited with code 137"))
      assertNull(runtime.memoryFailure())
    }
  }

  private fun aliveWithin(pid: Long, timeout: Duration): Boolean {
    val deadline = System.nanoTime() + timeout.toNanos()
    while (System.nanoTime() < deadline) {
      if (ProcessHandle.of(pid).map { !it.isAlive }.orElse(true)) return false
      Thread.sleep(50)
    }
    return ProcessHandle.of(pid).map { it.isAlive }.orElse(false)
  }

  @Test
  fun startFailureKillsDescendantsAndReleasesResources(@TempDir tempDir: Path) = runBlocking {
    val pidFile = tempDir.resolve("grandchild.pid")
    val jarPath = Files.createFile(tempDir.resolve("worker.jar"))
    val factory = StallingIsolationFactory(pidFile)
    val runtime = ProcessWorkerRuntime(
      config = ProcessWorkerRuntimeConfig(
        readyStallTimeout = Duration.ofSeconds(1),
        readyMaxWait = Duration.ofSeconds(10),
      ),
      jarPath = jarPath,
      isolationFactory = factory,
    )

    assertThrows<IllegalStateException> { runBlocking { runtime.start(LaunchConfig()) } }

    assertTrue(pidFile.exists(), "worker never spawned its grandchild")
    val grandchild = pidFile.readText().trim().toLong()
    assertFalse(
      aliveWithin(grandchild, Duration.ofSeconds(5)),
      "grandchild pid=$grandchild survived the failed start",
    )
    assertTrue(factory.isolation.closeCalled, "isolation was not released after failed start")
    assertFalse(WorkerPaths(runtime.workerId).workDir.exists(), "worker workDir was not deleted after failed start")
  }
}
