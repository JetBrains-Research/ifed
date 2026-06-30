package org.jetbrains.ifed.assigner.core

import kotlinx.coroutines.CompletableDeferred
import org.jetbrains.ifed.assigner.api.http.AgentAssignment
import org.jetbrains.ifed.assigner.api.http.AgentTaskRequest
import org.jetbrains.ifed.assigner.api.http.DatasetDescriptor
import org.jetbrains.ifed.common.types.Capabilities
import org.jetbrains.ifed.population.Version
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

data class WaitingAgent(
  val id: String,
  val population: String,
  val populations: Set<String>,
  val version: Version,
  val runtimeVersion: Version,
  val capabilities: Capabilities,
  val capacity: Int,
  val datasets: List<DatasetDescriptor>,
  val deferred: CompletableDeferred<AgentAssignment>,
)

class TooManyAgentsException : RuntimeException("Too many waiting agents")

class AgentRegistry(private val maxCapacity: Int) {

  private val agents = ConcurrentHashMap<String, WaitingAgent>()
  private val count = AtomicInteger(0)

  fun register(request: AgentTaskRequest): WaitingAgent {
    IterationSearch.validatePopulation(request.population)
    if (count.incrementAndGet() > maxCapacity) {
      count.decrementAndGet()
      throw TooManyAgentsException()
    }
    val agentId = UUID.randomUUID().toString()
    val populations = IterationSearch.expandPopulation(request.population).toSet()
    val waiting = WaitingAgent(
      id = agentId,
      population = request.population,
      populations = populations,
      version = request.version,
      runtimeVersion = request.runtimeVersion,
      capabilities = request.capabilities,
      capacity = request.capacity,
      datasets = request.datasets,
      deferred = CompletableDeferred(),
    )
    agents[agentId] = waiting
    return waiting
  }

  fun unregister(agentId: String) {
    val removed = agents.remove(agentId) ?: return
    count.decrementAndGet()
    removed.deferred.complete(AgentAssignment(agentId = "", tasks = emptyList()))
  }

  fun snapshot(): List<WaitingAgent> = agents.values.toList()

  fun complete(agentId: String, assignment: AgentAssignment): Boolean {
    val agent = agents.remove(agentId) ?: return false
    count.decrementAndGet()
    agent.deferred.complete(assignment)
    return true
  }
}
