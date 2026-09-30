package org.jetbrains.ifed.engine.sandbox.pool

import kotlinx.coroutines.runBlocking
import org.jetbrains.ifed.engine.sandbox.api.WorkerCleanupException
import org.jetbrains.ifed.engine.sandbox.common.WorkerPaths
import org.jetbrains.ifed.engine.sandbox.isolation.api.ProcessIsolation
import org.jetbrains.ifed.engine.sandbox.isolation.api.ProcessIsolationFactory
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.*

@Tag("sandbox")
class ProcessWorkerRuntimePartialStartupTest {
  private fun readyCommand(args: List<String>): List<String> = listOf(
    "/bin/sh", "-c", "touch \"\$1\"; exec sleep 300", "ready-worker", args[args.indexOf("--ready") + 1],
  )

  private fun factory(isolation: ProcessIsolation) = object : ProcessIsolationFactory {
    override fun create(workerId: String) = isolation
  }

  @ParameterizedTest
  @ValueSource(strings = ["paths", "jar", "setup", "command", "spawn", "observer"])
  fun `partial startup is cleaned and the same runtime can start again`(phase: String, @TempDir dir: Path) = runBlocking {
    var failing = true
    var setups = 0
    var closes = 0
    val resource = dir.resolve("isolation-resource")
    val failure = IllegalStateException("injected $phase failure")
    val registered = mutableListOf<Long>()
    val removed = mutableListOf<Long>()
    val isolation = object : ProcessIsolation {
      override fun setup() {
        setups++
        Files.createFile(resource)
        if (failing && phase == "setup") throw failure
      }
      override fun java(args: List<String>): List<String> {
        if (failing && phase == "command") throw failure
        if (failing && phase == "spawn") return listOf(dir.resolve("missing-executable").toString())
        return readyCommand(args)
      }
      override fun close() {
        closes++
        Files.delete(resource)
      }
    }
    val observer = object : WorkloadPidObserver {
      override suspend fun addPid(pid: Long) {
        registered.add(pid)
        if (failing && phase == "observer") throw failure
      }
      override suspend fun removePid(pid: Long) { removed.add(pid) }
    }
    val jar = dir.resolve("worker.jar")
    if (phase != "jar") Files.createFile(jar)
    val runtime = ProcessWorkerRuntime(ProcessWorkerRuntimeConfig(), jar, factory(isolation), observer)
    val paths = WorkerPaths(runtime.workerId)
    if (phase == "paths") Files.createFile(paths.workDir)
    try {
      runtime.stop()
      assertEquals(0, closes)
      val error = assertFailsWith<Exception> { runtime.start() }
      if (phase in setOf("setup", "command", "observer")) assertEquals(failure.message, error.message)
      assertFalse(runtime.alive())
      assertFalse(Files.exists(paths.workDir))
      assertFalse(Files.exists(resource))
      assertEquals(setups, closes)
      assertEquals(registered, removed)
      registered.forEach { assertFalse(ProcessHandle.of(it).map { p -> p.isAlive }.orElse(false)) }
      val closedAfterFailure = closes
      runtime.stop()
      runtime.stop()
      assertEquals(closedAfterFailure, closes)
      assertEquals(registered, removed)

      failing = false
      if (phase == "jar") Files.createFile(jar)
      assertEquals(paths.socketPath, runtime.start())
      assertTrue(runtime.alive())
      assertTrue(Files.exists(resource))
      runtime.stop()
      assertFalse(runtime.alive())
      assertFalse(Files.exists(paths.workDir))
      assertEquals(setups, closes)
      assertEquals(registered, removed)
      val closedAfterSuccess = closes
      runtime.stop()
      assertEquals(closedAfterSuccess, closes)
    } finally {
      runtime.close()
      paths.delete()
    }
  }

  @Test
  fun `setup error remains primary when isolation cleanup fails`(@TempDir dir: Path) = runBlocking {
    val original = IllegalStateException("setup failure")
    val cleanup = IllegalArgumentException("cleanup failure")
    var failClose = true
    var closes = 0
    val isolation = object : ProcessIsolation {
      override fun setup() { throw original }
      override fun java(args: List<String>): List<String> = error("Must not launch")
      override fun close() {
        closes++
        if (failClose) throw cleanup
      }
    }
    val runtime = ProcessWorkerRuntime(ProcessWorkerRuntimeConfig(), Files.createFile(dir.resolve("worker.jar")), factory(isolation))
    val paths = WorkerPaths(runtime.workerId)
    try {
      val error = assertFailsWith<IllegalStateException> { runtime.start() }
      assertEquals(original.message, error.message)
      assertEquals(listOf(cleanup.message), error.suppressed.map { it.message })
      assertFalse(Files.exists(paths.workDir))
      assertEquals(1, closes)
      failClose = false
      runtime.stop()
      assertEquals(2, closes)
      runtime.stop()
      assertEquals(2, closes)
    } finally {
      failClose = false
      runtime.close()
    }
  }

  @Test
  fun `failed directory deletion does not skip PID removal and can be retried`(@TempDir dir: Path) = runBlocking {
    var closes = 0
    val registered = mutableListOf<Long>()
    val removed = mutableListOf<Long>()
    val isolation = object : ProcessIsolation {
      override fun setup() {}
      override fun java(args: List<String>) = readyCommand(args)
      override fun close() { closes++ }
    }
    val observer = object : WorkloadPidObserver {
      override suspend fun addPid(pid: Long) { registered.add(pid) }
      override suspend fun removePid(pid: Long) { removed.add(pid) }
    }
    val runtime = ProcessWorkerRuntime(ProcessWorkerRuntimeConfig(), Files.createFile(dir.resolve("worker.jar")), factory(isolation), observer)
    val paths = WorkerPaths(runtime.workerId)
    val locked = paths.tmpDir.resolve("locked")
    try {
      runtime.start()
      Files.createDirectory(locked)
      Files.writeString(locked.resolve("data"), "test")
      Files.setPosixFilePermissions(locked, PosixFilePermissions.fromString("---------"))
      assertIs<java.nio.file.FileSystemException>(assertFailsWith<WorkerCleanupException> { runtime.stop() }.cause)
      assertFalse(runtime.alive())
      assertEquals(1, closes)
      assertEquals(registered, removed)
      Files.setPosixFilePermissions(locked, PosixFilePermissions.fromString("rwx------"))
      runtime.stop()
      assertFalse(Files.exists(paths.workDir))
      assertEquals(1, closes)
      assertEquals(registered, removed)
    } finally {
      if (Files.exists(locked)) Files.setPosixFilePermissions(locked, PosixFilePermissions.fromString("rwx------"))
      runtime.close()
    }
  }
}
