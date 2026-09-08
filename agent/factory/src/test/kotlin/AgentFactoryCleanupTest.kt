package org.jetbrains.ifed.agent.factory

import kotlinx.coroutines.runBlocking
import org.jetbrains.ifed.agent.core.TaskHistoryStorage
import org.jetbrains.ifed.assigner.api.http.AgentAbortBatch
import org.jetbrains.ifed.assigner.api.http.AgentLogBatch
import org.jetbrains.ifed.assigner.api.http.AgentProposal
import org.jetbrains.ifed.assigner.api.http.AgentSubmission
import org.jetbrains.ifed.assigner.api.http.AgentTaskRequest
import org.jetbrains.ifed.assigner.api.http.AssignerAgentApi
import org.jetbrains.ifed.assigner.api.http.DependencyResolveRequest
import org.jetbrains.ifed.population.Version
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread
import kotlin.test.assertTrue

/** A local bridge dir keeps dependency resolution offline, so the assigner is never called. */
private object UnusedAssigner : AssignerAgentApi {
  override suspend fun assign(request: AgentTaskRequest) = error("unexpected assign")
  override suspend fun propose(proposal: AgentProposal) = error("unexpected propose")
  override suspend fun submit(result: AgentSubmission) = error("unexpected submit")
  override suspend fun resolveDependencies(request: DependencyResolveRequest) = error("unexpected resolveDependencies")
  override suspend fun ingestLogs(batch: AgentLogBatch) = error("unexpected ingestLogs")
  override suspend fun abort(batch: AgentAbortBatch) = error("unexpected abort")
}

@Tag("sandbox")
class AgentFactoryCleanupTest {

  /** Worker processes are direct children of this JVM, so they can be tracked by PID. */
  private class ChildWatcher {
    private val preexisting = ProcessHandle.current().children().map { it.pid() }.toList().toSet()
    private val seen = ConcurrentHashMap.newKeySet<Long>()
    private val poller = thread(isDaemon = true) {
      while (true) {
        ProcessHandle.current().children().forEach { if (it.pid() !in preexisting) seen.add(it.pid()) }
        try {
          Thread.sleep(20)
        } catch (_: InterruptedException) {
          return@thread
        }
      }
    }

    fun stop() {
      poller.interrupt()
      poller.join(1000)
    }

    val spawned: Set<Long> get() = seen.toSet()
    fun alive(): List<Long> = seen.filter { pid -> ProcessHandle.of(pid).map { it.isAlive }.orElse(false) }
  }

  // A local bridge dir keeps dependency resolution offline. The resolver requires it to hold a
  // bridge library; these tests exercise worker-process lifecycle, so a placeholder is enough.
  private fun bridgeDir(tempDir: Path): Path =
    Files.createDirectories(tempDir.resolve("bridge")).also {
      Files.createFile(it.resolve("libpytorch_agent_bridge-test.dylib"))
    }

  private fun config(cacheDir: Path, bridgeDir: Path) = AgentConfig(
    serverEndpoint = "http://127.0.0.1:1",
    population = "/test",
    version = Version(1, 0, 0),
    cacheDir = cacheDir,
    serverOverride = UnusedAssigner,
    localBridgeDir = bridgeDir,
  )

  @Test
  fun failedCreateLeavesNoWorkerProcesses(@TempDir tempDir: Path) {
    val cacheDir = tempDir.resolve("cache")
    val datastoreDir = cacheDir.resolve("datastore").also { Files.createDirectories(it) }
    // A regular file where the task-history dataset dir belongs. create() opens that dataset only
    // after the worker pool is started and diagnostics have run, so the failure lands in the window
    // where a worker process is already alive.
    Files.createFile(datastoreDir.resolve(TaskHistoryStorage.metadata.name))
    val bridgeDir = bridgeDir(tempDir)

    val watcher = ChildWatcher()
    val failure = assertThrows<Exception> {
      runBlocking { AgentFactory.create(config(cacheDir, bridgeDir)) }
    }
    watcher.stop()

    println("create() failed with: $failure")
    assertTrue(watcher.spawned.isNotEmpty(), "no worker process was spawned, so this test proves nothing")
    assertTrue(watcher.alive().isEmpty(), "worker processes survived the failed create(): ${watcher.alive()}")
  }

  @Test
  fun closeStopsWorkerProcesses(@TempDir tempDir: Path) {
    val cacheDir = tempDir.resolve("cache")
    Files.createDirectories(cacheDir.resolve("datastore"))
    val bridgeDir = bridgeDir(tempDir)

    val watcher = ChildWatcher()
    val agent = runBlocking { AgentFactory.create(config(cacheDir, bridgeDir)) }
    // Diagnostics leave the worker idle rather than stopped, so it is still alive here.
    assertTrue(watcher.alive().isNotEmpty(), "diagnostics left no live worker, so close() has nothing to stop")

    agent.close()
    watcher.stop()
    assertTrue(watcher.alive().isEmpty(), "worker processes survived close(): ${watcher.alive()}")
  }
}
