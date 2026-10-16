package org.jetbrains.ifed.engine.sandbox.pool

import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.util.concurrent.TimeUnit

private val terminationLog = LoggerFactory.getLogger("org.jetbrains.ifed.engine.sandbox.pool.ProcessTermination")
private val workerProcRoot = Path.of("/proc").takeIf { Files.exists(it.resolve("self/stat")) }

internal fun isWorkerProcessRunning(handle: ProcessHandle, procRoot: Path? = workerProcRoot): Boolean {
  if (!handle.isAlive) return false
  if (procRoot == null) return true
  return try {
    val state = Files.readString(procRoot.resolve("${handle.pid()}/stat"))
      .substringAfterLast(") ", "").firstOrNull()
    state == null || state !in setOf('Z', 'X', 'x')
  } catch (_: NoSuchFileException) {
    false
  } catch (_: Exception) {
    handle.isAlive
  }
}

internal fun terminateWorkerProcess(
  process: Process,
  descendants: MutableSet<ProcessHandle>,
  workerId: String,
  procRoot: Path? = workerProcRoot,
) {
  val failures = mutableListOf<Exception>()
  fun attempt(action: () -> Unit) {
    try {
      action()
    } catch (e: Exception) {
      failures.add(e)
      terminationLog.warn("Worker {}: shutdown operation failed", workerId, e)
    }
  }

  // Capture children before the parent exits, retaining survivors for another stop attempt.
  attempt { process.descendants().use { children -> children.forEach { descendants.add(it) } } }
  attempt { process.destroy() }
  var exited = false
  attempt { exited = process.waitFor(5, TimeUnit.SECONDS) }
  if (!exited) {
    attempt { process.destroyForcibly() }
    attempt { process.waitFor(2, TimeUnit.SECONDS) }
  }

  for (child in descendants) attempt { child.destroyForcibly() }
  val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
  val children = descendants.iterator()
  while (children.hasNext()) {
    val child = children.next()
    attempt {
      while (isWorkerProcessRunning(child, procRoot) && System.nanoTime() < deadline) {
        Thread.sleep(50)
      }
      if (!isWorkerProcessRunning(child, procRoot)) children.remove()
    }
  }

  var parentStopped = false
  attempt { parentStopped = !process.isAlive }
  if (!parentStopped || descendants.isNotEmpty()) {
    throw IllegalStateException("Worker process termination could not be confirmed").also { error ->
      failures.forEach(error::addSuppressed)
    }
  }
}
