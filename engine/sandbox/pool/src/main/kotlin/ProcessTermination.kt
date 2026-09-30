package org.jetbrains.ifed.engine.sandbox.pool

import org.slf4j.LoggerFactory
import java.util.concurrent.TimeUnit

private val terminationLog = LoggerFactory.getLogger("org.jetbrains.ifed.engine.sandbox.pool.ProcessTermination")

internal fun terminateWorkerProcess(process: Process, descendants: MutableSet<ProcessHandle>, workerId: String) {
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
  val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
  val children = descendants.iterator()
  while (children.hasNext()) {
    val child = children.next()
    attempt {
      if (child.isAlive) child.onExit().get(maxOf(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS)
      if (!child.isAlive) children.remove()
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
