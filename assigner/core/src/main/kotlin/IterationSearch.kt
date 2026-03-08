package org.jetbrains.ifed.assigner.core

import io.temporal.client.WorkflowClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.ifed.artifactStorage.factory.createArtifactStorage
import org.jetbrains.ifed.assigner.api.http.AgentTask
import org.jetbrains.ifed.driver.api.temporal.Constants.Companion.SA_ASSIGNABLE
import org.jetbrains.ifed.driver.api.temporal.Constants.Companion.SA_POPULATION
import org.jetbrains.ifed.driver.api.temporal.FederatedIterationWorkflow
import org.jetbrains.ifed.engine.api.common.ExecutionEngineType
import org.jetbrains.ifed.population.Version
import org.slf4j.LoggerFactory.getLogger
import java.time.Duration

class IterationSearch(private val client: WorkflowClient, private val searchTimeout: Duration) {
  companion object {
    private val log = getLogger(IterationSearch::class.java)
    private val SAFE_POPULATION_PATTERN = Regex("^[a-zA-Z0-9/_-]*$")

    private fun sanitizePopulation(population: String): String {
      require(SAFE_POPULATION_PATTERN.matches(population)) {
        "Invalid population value: contains disallowed characters"
      }
      return population
    }

    fun expandPopulation(population: String): List<String> {
      val normalized = if (population.startsWith("/")) population else "/$population"
      val parts = normalized.split("/").filter { it.isNotEmpty() }

      return listOf("/") + parts.scan("") { acc, part ->
        if (acc.isEmpty()) "/$part" else "$acc/$part"
      }.drop(1)
    }

    fun makeQuery(populations: List<String>): String {
      val populationFilter = if (populations.isEmpty()) {
        ""
      } else {
        val populationExpr = populations.joinToString(", ") { "'${sanitizePopulation(it)}'" }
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
    engines: Set<ExecutionEngineType>,
    accessTtl: Duration,
  ): List<AgentTask> = withContext(Dispatchers.IO) {
    log.debug("Searching for eligible tasks: ${query.replace("\n", " ")}")
    val result = withTimeoutOrNull(searchTimeout.toMillis()) {
      val executions = client.listExecutions(query).toList()
      executions.map { exec ->
        async {
          log.debug("Found workflow: workflowId={}, runId={}", exec.execution.workflowId, exec.execution.runId)
          val iteration = client.newWorkflowStub(
            FederatedIterationWorkflow::class.java,
            exec.execution.workflowId
          )

          log.debug("Querying workflow {} for agentTask", exec.execution.workflowId)
          try {
            val task = iteration.agentTask()
            log.debug("Query succeeded for workflow {}", exec.execution.workflowId)
            task
          } catch (e: Exception) {
            log.debug("Query failed for workflow {}: {}", exec.execution.workflowId, e.message)
            null
          }
        }
      }.awaitAll().filterNotNull().filter { agentTask ->
        val taskVersion = agentTask.population.version
        val matched = taskVersion.contains(version)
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
      }.map { task ->
        createArtifactStorage(task.storage).use { storage ->
          task.copy(
            plan = storage.readAccess(task.plan, accessTtl),
            state = storage.readAccess(task.state, accessTtl),
            storage = storage.accessStorage,
          )
        }
      }
    }

    if (result == null) {
      log.warn("Search timed out after {}s for population '{}'", searchTimeout.seconds, population)
      return@withContext emptyList()
    }

    log.debug("Found {} tasks with population '{}'", result.size, population)
    return@withContext result
  }
}
