package org.jetbrains.ifed.assigner.core

import io.temporal.client.WorkflowClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.ifed.assigner.api.http.AgentTask
import org.jetbrains.ifed.driver.api.temporal.Constants.Companion.SA_ASSIGNABLE
import org.jetbrains.ifed.driver.api.temporal.Constants.Companion.SA_POPULATION
import org.jetbrains.ifed.driver.api.temporal.FederatedIterationWorkflow
import org.jetbrains.ifed.engine.api.ExecutionEngineType
import org.jetbrains.ifed.population.Version
import org.slf4j.LoggerFactory.getLogger

class IterationSearch(private val client: WorkflowClient) {
  companion object {
    private val log = getLogger(IterationSearch::class.java)

    fun expandPopulation(population: String): List<String> {
      if (population == "/") return listOf("/") // "/" means root population

      val normalized = if (population.startsWith("/")) population else "/$population"
      return normalized.split("/")
        .filter { it.isNotEmpty() }
        .scan("") { acc, part -> if (acc.isEmpty()) "/$part" else "$acc/$part" }
        .drop(1)
    }

    fun makeQuery(populations: List<String>): String {
      val populationFilter = if (populations.isEmpty()) {
        // Empty list means all populations (no filter on population)
        ""
      } else {
        val populationExpr = populations.joinToString(", ") { "'$it'" }
        "$SA_POPULATION IN ($populationExpr) AND\n            "
      }

      return """
            WorkflowType = 'FederatedIterationWorkflow' AND
            ${populationFilter}$SA_ASSIGNABLE = true AND
            ExecutionStatus = 'Running'
        """.trimIndent()
    }
  }

  suspend fun searchAgentTasks(
    query: String,
    version: Version,
    population: String,
    agentId: String,
    engines: Set<ExecutionEngineType>,
  ): List<AgentTask> = withContext(Dispatchers.IO) {
    log.debug("Searching for eligible tasks: ${query.replace("\n", " ")}")
    val agentTasks = client.listExecutions(query).map {
      log.debug("Found workflow: workflowId={}, runId={}", it.execution.workflowId, it.execution.runId)
      val iteration = client.newWorkflowStub(
        FederatedIterationWorkflow::class.java,
        it.execution.workflowId
      )

      log.debug("Querying workflow {} for agentTask", it.execution.workflowId)
      val task = iteration.agentTask(agentId)
      log.debug("Query succeeded for workflow {}", it.execution.workflowId)
      task
    }.filter { agentTask ->
      val taskVersion = agentTask.population.version
      val matched = version in taskVersion.min..taskVersion.max
      log.debug(
        "Iteration {} (task {}/[{}]) matched ({}) to agent from '{}' by version: {} <=> {}",
        agentTask.iterationId,
        agentTask.taskId,
        agentTask.iterationNumber,
        matched,
        population,
        version,
        taskVersion
      )

      matched
    }.filter { agentTask ->
      val matched = agentTask.engine.type in engines
      log.debug("Iteration {} matched ({}) to engines: {}", agentTask.iterationId, matched, engines)
      matched
    }.toList()
    log.debug("Found {} tasks with population '{}'", agentTasks.size, population)
    return@withContext agentTasks
  }
}
