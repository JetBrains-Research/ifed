package org.jetbrains.ifed.assigner.core

import kotlinx.coroutines.*
import org.jetbrains.ifed.assigner.api.http.AgentAssignment
import org.jetbrains.ifed.assigner.api.http.AgentTask
import org.jetbrains.ifed.common.types.CapabilityMatcher
import org.slf4j.LoggerFactory
import java.time.Duration
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.toKotlinDuration

class AssignmentPoller(
  private val registry: AgentRegistry,
  private val search: IterationSearch,
  private val pollerInterval: Duration,
  private val accessTtl: Duration,
) : AutoCloseable {
  companion object {
    private val log = LoggerFactory.getLogger(AssignmentPoller::class.java)
  }

  private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
  private val started = AtomicBoolean(false)

  fun start() {
    check(started.compareAndSet(false, true)) { "AssignmentPoller already started" }
    scope.launch {
      log.info("Assignment poller started with interval={}ms", pollerInterval.toMillis())
      while (isActive) {
        try {
          poll()
        } catch (e: CancellationException) {
          throw e
        } catch (e: Exception) {
          log.error("Poller cycle failed", e)
        }
        delay(pollerInterval.toKotlinDuration())
      }
    }
  }

  override fun close() {
    scope.cancel()
  }

  private suspend fun poll() {
    val waiting = registry.snapshot()
    if (waiting.isEmpty()) return

    val rawTasks = search.searchRawTasks(IterationSearch.ALL_ASSIGNABLE_QUERY)
    if (rawTasks.isEmpty()) {
      log.debug("Poller: {} agents waiting, no assignable tasks found", waiting.size)
      return
    }

    log.debug("Poller: {} raw tasks for {} waiting agents", rawTasks.size, waiting.size)

    val signedTasksThisRound = mutableMapOf<String, AgentTask>()
    for (agent in waiting) {
      val matchedTasks = rawTasks.filter { task ->
        val taskPopulation = task.population.name.let { if (it.startsWith("/")) it else "/$it" }
        val populationMatch = taskPopulation in agent.populations
        val versionMatch = task.population.version.contains(agent.version)
        val capabilityMatch =
          CapabilityMatcher.matches(agent.capabilities, task.policy.require, task.engine.type)
        populationMatch && versionMatch && capabilityMatch
      }

      if (matchedTasks.isEmpty()) continue

      val resolved = withContext(Dispatchers.IO) {
        matchedTasks.take(agent.capacity).map { task ->
          signedTasksThisRound.getOrPut(task.iterationId) {
            search.signTask(task, accessTtl)
          }
        }
      }

      val assignment = AgentAssignment(
        agentId = agent.id,
        tasks = resolved,
      )

      if (registry.complete(agent.id, assignment)) {
        log.info("Assigned {} tasks to agent {} (population={})", resolved.size, agent.id, agent.population)
      }
    }
  }
}
