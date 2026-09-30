package org.jetbrains.ifed.engine.sandbox.isolation.linux

import com.google.protobuf.ByteString
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.jetbrains.ifed.engine.api.common.ExecutionFailure
import org.jetbrains.ifed.engine.api.common.ExecutionStage
import org.jetbrains.ifed.engine.api.common.FailureReason
import org.jetbrains.ifed.engine.sandbox.api.WorkerRuntimeFactory
import org.jetbrains.ifed.engine.sandbox.common.WorkerPaths
import org.jetbrains.ifed.engine.sandbox.isolation.api.IsolationConfig
import org.jetbrains.ifed.engine.sandbox.isolation.api.ProcessIsolation
import org.jetbrains.ifed.engine.sandbox.isolation.api.ProcessIsolationFactory
import org.jetbrains.ifed.engine.sandbox.pool.ProcessWorkerRuntime
import org.jetbrains.ifed.engine.sandbox.pool.ProcessWorkerRuntimeConfig
import org.jetbrains.ifed.engine.sandbox.pool.WorkerCommand
import org.jetbrains.ifed.engine.sandbox.pool.WorkerPool
import org.jetbrains.ifed.engine.sandbox.pool.WorkerPoolConfig
import org.jetbrains.ifed.engine.sandbox.pool.WorkloadPidObserver
import org.jetbrains.ifed.sandbox.CommandType
import org.jetbrains.ifed.sandbox.ExecuteRequest
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.jar.Attributes
import java.util.jar.JarOutputStream
import java.util.jar.Manifest
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.*

object LinuxWorkerOomScenario {
  @JvmStatic
  fun main(args: Array<String>) = runBlocking {
    val selfCgroup = Path.of("/sys/fs/cgroup" + Path.of("/proc/self/cgroup").readText()
      .lineSequence().first { it.startsWith("0::") }.removePrefix("0::"))
    assertEquals("supervisor", selfCgroup.fileName.toString())
    val workers = selfCgroup.parent
    assertEquals("workers", workers.fileName.toString())
    val classpath = System.getProperty("java.class.path").split(File.pathSeparator).map(Path::of)
    val jar = Files.createTempFile("oom-worker-", ".jar")
    val manifest = Manifest().apply {
      mainAttributes[Attributes.Name.MANIFEST_VERSION] = "1.0"
      mainAttributes[Attributes.Name.MAIN_CLASS] = NativeMemoryWorker::class.java.name
      mainAttributes[Attributes.Name.CLASS_PATH] = classpath.joinToString(" ") { it.toUri().toASCIIString() }
    }
    JarOutputStream(Files.newOutputStream(jar), manifest).use { }
    val closedOomCounts = mutableListOf<Long>()
    val startedPids = mutableListOf<Long>()
    val removedPids = mutableListOf<Long>()
    val runtimes = mutableListOf<ProcessWorkerRuntime>()
    try {
      LinuxProcessIsolationFactory(IsolationConfig(512, 1, readablePaths = classpath)).use { linux ->
        val isolationFactory = object : ProcessIsolationFactory {
          override fun create(workerId: String): ProcessIsolation {
            val delegate = linux.create(workerId)
            val cgroup = workers.resolve("ifed-worker-$workerId")
            return object : ProcessIsolation by delegate {
              override fun setup() {
                delegate.setup()
                assertEquals("536870912", cgroup.resolve("memory.max").readText().trim())
                assertEquals(0L, delegate.oomKillCount())
                // Disable swap in the fixture to make the memory-limit kill deterministic.
                cgroup.resolve("memory.swap.max").writeText("0")
              }
              override fun close() {
                closedOomCounts.add(assertNotNull(delegate.oomKillCount()))
                assertTrue(cgroup.resolve("cgroup.procs").readText().isBlank(), "Worker processes survived cleanup")
                delegate.close()
                assertFalse(cgroup.exists(), "Worker cgroup was leaked")
              }
            }
          }
        }
        val observer = object : WorkloadPidObserver {
          override suspend fun addPid(pid: Long) { startedPids.add(pid) }
          override suspend fun removePid(pid: Long) { removedPids.add(pid) }
        }
        val runtimeFactory = object : WorkerRuntimeFactory {
          override fun create() = ProcessWorkerRuntime(
            ProcessWorkerRuntimeConfig(readyMaxWait = Duration.ofSeconds(45)), jar, isolationFactory, observer,
          ).also { runtimes.add(it) }
        }
        WorkerPool(WorkerPoolConfig(1, Duration.ofMinutes(5), Duration.ofSeconds(30)), runtimeFactory).use { pool ->
          pool.start()
          val firstIdentity = withTimeout(60_000) { pool.post(command("healthy"), affinityKey = "task") }.decodeToString()
          assertTrue(firstIdentity.isNotBlank())
          val failure = assertFailsWith<ExecutionFailure> {
            withTimeout(60_000) { pool.post(command("oom"), affinityKey = "task") }
          }
          assertEquals(FailureReason.WORKER_OOM_KILLED, failure.reason)
          assertEquals(ExecutionStage.SOURCE_PREPARATION, failure.stage)
          assertTrue(failure.suppressed.isEmpty(), "OOM recovery had cleanup failures: ${failure.suppressed.toList()}")
          assertEquals(1, closedOomCounts.size)
          assertTrue(closedOomCounts.single() > 0, "Kernel did not report an OOM kill")
          println("Kernel oom_kill=${closedOomCounts.single()}; reason=${failure.reason}; stage=${failure.stage}")
          assertEquals(startedPids, removedPids)
          assertTrue(runtimes.none { it.alive() })
          assertTrue(runtimes.none { WorkerPaths(it.workerId).workDir.exists() })

          val nextIdentity = withTimeout(60_000) { pool.post(command("healthy"), affinityKey = "task") }.decodeToString()
          assertNotEquals(firstIdentity, nextIdentity, "Request reused the killed worker process")
          assertEquals(2, startedPids.size)
          assertTrue(runtimes.any { it.alive() })
          assertTrue(runtimes.all { it.memoryFailure() == null }, "Replacement retained stale OOM evidence")
        }
        assertEquals(2, closedOomCounts.size)
        assertEquals(0L, closedOomCounts.last())
        assertEquals(startedPids, removedPids)
        assertTrue(runtimes.none { it.alive() || WorkerPaths(it.workerId).workDir.exists() })
        Files.list(workers).use { entries ->
          assertEquals(listOf("supervisor"), entries.filter(Files::isDirectory).map { it.fileName.toString() }.toList())
        }
      }
    } finally {
      Files.deleteIfExists(jar)
    }
    println("KERNEL_OOM_RECOVERY_PASSED")
  }

  private fun command(action: String) = object : WorkerCommand {
    override fun makeRequest(inputDir: Path, outputDir: Path): ExecuteRequest {
      Files.writeString(inputDir.resolve("request"), action)
      Files.writeString(outputDir.resolve("partial-output"), "cleanup probe")
      return ExecuteRequest.newBuilder().setCommandType(CommandType.CT_FEDERATE)
        .setPayload(ByteString.copyFromUtf8(action)).build()
    }
    override fun done() {}
  }
}
