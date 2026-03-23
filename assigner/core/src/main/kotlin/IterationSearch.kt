package org.jetbrains.ifed.assigner.core

import io.temporal.client.WorkflowClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.toKotlinDuration
import org.jetbrains.ifed.artifactStorage.factory.createArtifactStorage
import org.jetbrains.ifed.assigner.api.http.AgentTask
import org.jetbrains.ifed.common.types.Capabilities
import org.jetbrains.ifed.common.types.CapabilityMatcher
import org.jetbrains.ifed.driver.api.temporal.Constants.Companion.SA_ASSIGNABLE
import org.jetbrains.ifed.driver.api.temporal.Constants.Companion.SA_POPULATION
import org.jetbrains.ifed.driver.api.temporal.FederatedIterationWorkflow
import org.slf4j.LoggerFactory.getLogger
import java.time.Duration

class IterationSearch(private val client: WorkflowClient, private val searchTimeout: Duration) {
  companion object {
    private val log = getLogger(IterationSearch::class.java)
    private val SAFE_POPULATION_PATTERN = Regex("^[a-zA-Z0-9/_-]*$")
    private const val MAX_POPULATION_LENGTH = 256

    fun validatePopulation(population: String) {
      require(population.length <= MAX_POPULATION_LENGTH) {
        "Population value too long: ${population.length} > $MAX_POPULATION_LENGTH"
      }
      require(SAFE_POPULATION_PATTERN.matches(population)) {
        "Invalid population value: contains disallowed characters"
      }
    }

    fun expandPopulation(population: String): List<String> {
      val normalized = if (population.startsWith("/")) population else "/$population"
      val parts = normalized.split("/").filter { it.isNotEmpty() }

      return listOf("/") + parts.scan("") { acc, part ->
        if (acc.isEmpty()) "/$part" else "$acc/$part"
      }.drop(1)
    }

    val ALL_ASSIGNABLE_QUERY = makeQuery(emptyList())

    fun makeQuery(populations: List<String>): String {
      val populationFilter = if (populations.isEmpty()) {
        ""
      } else {
        val uniquePopulations = populations.toSet()
        uniquePopulations.forEach { validatePopulation(it) }
        val populationExpr = uniquePopulations.joinToString(", ") { "'$it'" }
        "$SA_POPULATION IN ($populationExpr) AND\n            "
      }

      return """
            WorkflowType = 'FederatedIterationWorkflow' AND
            ${populationFilter}$SA_ASSIGNABLE = true AND
            ExecutionStatus = 'Running'
        """.trimIndent()
    }
  }

  /**
   * Searches for all assignable tasks and returns them WITHOUT signed URLs.
   * Version/engine filtering happens in the caller (poller).
   */
  suspend fun searchRawTasks(
    query: String,
/*=======
    version: Version,
    population: String,
    engines: Set<ExecutionEngineType>,
    accessTtl: Duration,
    capabilities: Capabilities,
>>>>>>> 9c54e4f0 (capability support)*/
  ): List<AgentTask> = withContext(Dispatchers.IO) {
    log.debug("Searching for raw tasks: ${query.replace("\n", " ")}")
    val result = withTimeoutOrNull(searchTimeout.toKotlinDuration()) {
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
      }.awaitAll().filterNotNull()
/*=======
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
      }.filter { agentTask ->
        val matched = CapabilityMatcher.matches(capabilities, agentTask.policy.require)
        log.debug("Iteration {} matched ({}) to capabilities: {}", agentTask.iterationId, matched, capabilities)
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
>>>>>>> 9c54e4f0 (capability support)*/
    }

    if (result == null) {
      log.warn("Search timed out after {}s", searchTimeout.seconds)
      return@withContext emptyList()
    }

    log.debug("Found {} raw tasks", result.size)
    return@withContext result
  }

  /**
   * Generates signed URLs for a single task's plan and state artifacts.
   */
  suspend fun signTask(task: AgentTask, accessTtl: Duration): AgentTask = withContext(Dispatchers.IO) {
    createArtifactStorage(task.storage).use { storage ->
      task.copy(
        plan = storage.readAccess(task.plan, accessTtl),
        state = storage.readAccess(task.state, accessTtl),
        storage = storage.accessStorage,
      )
    }
  }
}
