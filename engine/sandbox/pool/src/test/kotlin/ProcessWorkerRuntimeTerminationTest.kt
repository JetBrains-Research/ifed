package org.jetbrains.ifed.engine.sandbox.pool

import kotlinx.coroutines.runBlocking
import org.jetbrains.ifed.engine.sandbox.common.WorkerPaths
import org.jetbrains.ifed.engine.sandbox.isolation.api.ProcessIsolation
import org.jetbrains.ifed.engine.sandbox.isolation.api.ProcessIsolationFactory
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.stream.Stream
import kotlin.test.*

@Tag("sandbox")
class ProcessWorkerRuntimeTerminationTest {
  private class FaultyProcess(val delegate: Process) : Process() {
    var refuseTermination = true
    override fun getOutputStream() = delegate.outputStream
    override fun getInputStream() = delegate.inputStream
    override fun getErrorStream() = delegate.errorStream
    override fun isAlive() = delegate.isAlive
    override fun waitFor() = delegate.waitFor()
    override fun exitValue() = delegate.exitValue()
    override fun waitFor(timeout: Long, unit: TimeUnit) = if (refuseTermination) false else delegate.waitFor(timeout, unit)
    override fun descendants(): Stream<ProcessHandle> = throw IllegalStateException("sysctl failed")
    override fun destroy() { if (!refuseTermination) delegate.destroy() }
    override fun destroyForcibly(): Process {
      if (!refuseTermination) delegate.destroyForcibly()
      return this
    }
  }

  @Test
  fun `failed termination retains the worker and resources until retry succeeds`(@TempDir dir: Path) = runBlocking {
    var closed = 0
    val removed = mutableListOf<Long>()
    val factory = object : ProcessIsolationFactory {
      override fun create(workerId: String) = object : ProcessIsolation {
        override fun setup() {}
        override fun java(args: List<String>) = listOf(
          "/bin/sh", "-c", "touch \"\$1\"; exec sleep 300", "ready-worker", args[args.indexOf("--ready") + 1],
        )
        override fun close() { closed++ }
      }
    }
    val observer = object : WorkloadPidObserver {
      override suspend fun addPid(pid: Long) {}
      override suspend fun removePid(pid: Long) { removed.add(pid) }
    }
    val runtime = ProcessWorkerRuntime(ProcessWorkerRuntimeConfig(), Files.createFile(dir.resolve("worker.jar")), factory, observer)
    val paths = WorkerPaths(runtime.workerId)
    var injected: FaultyProcess? = null
    try {
      runtime.start()
      val processField = ProcessWorkerRuntime::class.java.getDeclaredField("process").apply { isAccessible = true }
      val faulty = FaultyProcess(processField.get(runtime) as Process).also { injected = it }
      processField.set(runtime, faulty)

      assertFailsWith<IllegalStateException> { runtime.stop() }
      assertTrue(runtime.alive())
      assertTrue(Files.exists(paths.workDir))
      assertEquals(0, closed)
      assertTrue(removed.isEmpty())
      assertFailsWith<IllegalStateException> { runtime.start() }
      assertSame(faulty, processField.get(runtime))

      faulty.refuseTermination = false
      runtime.stop()
      assertFalse(runtime.alive())
      assertFalse(faulty.delegate.isAlive)
      assertFalse(Files.exists(paths.workDir))
      assertEquals(1, closed)
      assertEquals(listOf(faulty.delegate.pid()), removed)
      runtime.start()
      assertTrue(runtime.alive())
      runtime.stop()
      assertEquals(2, closed)
    } finally {
      injected?.let {
        it.refuseTermination = false
        it.delegate.destroyForcibly().waitFor(5, TimeUnit.SECONDS)
      }
      runtime.close()
    }
  }
}
