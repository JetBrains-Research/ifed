package org.jetbrains.ifed.tool

import io.grpc.*
import io.temporal.api.enums.v1.WorkflowExecutionStatus
import io.temporal.api.workflow.v1.WorkflowExecutionInfo
import io.temporal.api.workflowservice.v1.ListWorkflowExecutionsRequest
import io.temporal.api.workflowservice.v1.ListWorkflowExecutionsResponse
import io.temporal.api.workflowservice.v1.RespondWorkflowTaskCompletedRequest
import io.temporal.api.workflowservice.v1.StartWorkflowExecutionRequest
import io.temporal.api.workflowservice.v1.StartWorkflowExecutionResponse
import io.temporal.client.WorkflowClient
import io.temporal.serviceclient.WorkflowServiceStubs
import io.temporal.serviceclient.WorkflowServiceStubsOptions
import io.temporal.testserver.TestServer
import org.slf4j.LoggerFactory
import java.util.concurrent.ConcurrentHashMap
import io.temporal.api.common.v1.WorkflowExecution as ProtoWorkflowExecution

/**
 * Embedded Temporal server with in-memory workflow execution tracking.
 * Wraps TestServer and intercepts gRPC calls to implement ListWorkflowExecutions.
 */
class EmbeddedTemporalServer : AutoCloseable {
  companion object {
    private val log = LoggerFactory.getLogger(EmbeddedTemporalServer::class.java)
  }

  // Disable time-skipping (false) to allow real-time workflow execution
  // Second parameter is initial time in milliseconds (0L for current time)
  private val testServer: TestServer.InProcessTestServer = TestServer.createServer(false, System.currentTimeMillis())
  private val tracker = WorkflowExecutionTracker()

  private val managedChannel: ManagedChannel = testServer.channel

  private val serviceStubs: WorkflowServiceStubs by lazy {
    WorkflowServiceStubs.newServiceStubs(
      WorkflowServiceStubsOptions.newBuilder()
        .setChannel(managedChannel)
        .addGrpcClientInterceptor(WorkflowTrackingClientInterceptor(tracker))
        .build()
    )
  }

  val workflowClient: WorkflowClient by lazy {
    WorkflowClient.newInstance(serviceStubs)
  }

  override fun close() {
    log.info("Stopping embedded Temporal server...")
    serviceStubs.shutdown()
    testServer.close()
    log.info("Embedded Temporal server stopped")
  }
}

/**
 * Tracks workflow executions in memory.
 */
class WorkflowExecutionTracker {
  companion object {
    private val log = LoggerFactory.getLogger(WorkflowExecutionTracker::class.java)
  }

  val executions = ConcurrentHashMap<String, TrackedExecution>()

  data class TrackedExecution(
    val workflowId: String,
    val runId: String,
    val workflowType: String,
    val searchAttributes: Map<String, String>
  )

  fun track(
    workflowId: String,
    runId: String,
    workflowType: String,
    searchAttributes: Map<String, String> = emptyMap()
  ) {
    executions[workflowId] = TrackedExecution(workflowId, runId, workflowType, searchAttributes)
  }

  fun updateSearchAttributes(workflowId: String, searchAttributes: Map<String, String>) {
    val existing = executions[workflowId]
    if (existing != null) {
      val updatedAttrs = existing.searchAttributes.toMutableMap()
      updatedAttrs.putAll(searchAttributes)
      executions[workflowId] = existing.copy(searchAttributes = updatedAttrs)
      log.debug("Updated search attributes for workflow {}: {}", workflowId, updatedAttrs)
    }
  }

  fun updateAllIterationWorkflows(searchAttributes: Map<String, String>) {
    executions.values
      .filter { it.workflowType == "FederatedIterationWorkflow" }
      .forEach { exec ->
        val updatedAttrs = exec.searchAttributes.toMutableMap()
        updatedAttrs.putAll(searchAttributes)
        executions[exec.workflowId] = exec.copy(searchAttributes = updatedAttrs)
        log.debug("Updated search attributes for iteration workflow {}: {}", exec.workflowId, updatedAttrs)
      }
  }

  fun list(query: String): List<TrackedExecution> {
    log.debug("Listing executions with query: {}", query.replace("\n", " "))
    log.debug("Total tracked executions: {}", executions.size)
    executions.values.forEach {
      log.debug("  - Workflow {} (type={}): {}", it.workflowId, it.workflowType, it.searchAttributes)
    }

    if (query.isBlank()) return executions.values.toList()
    val result = executions.values.filter { matchesQuery(it, query) }
    log.debug("Found {} matching executions", result.size)
    return result
  }

  fun matchesQuery(execution: TrackedExecution, query: String): Boolean {
    val conditions = query.split("AND").map { it.trim() }

    return conditions.all { condition ->
      val result = when {
        condition.contains("WorkflowType") -> {
          val type = extractValue(condition)
          val matches = execution.workflowType == type
          log.debug("  Condition 'WorkflowType': expected='$type', actual='${execution.workflowType}', matches=$matches")
          matches
        }

        condition.contains("ExecutionStatus") -> {
          val expected = extractValue(condition)
          val matches = expected == "Running"
          log.debug("  Condition 'ExecutionStatus': expected='$expected', matches=$matches")
          matches
        }

        condition.contains(" IN ") -> {
          val key = condition.substringBefore(" IN ").trim()
          val valuesStr = condition.substringAfter("(").substringBefore(")").trim()
          val values = valuesStr.split(",").map { it.trim().trim('\'') }
          val attrValue = execution.searchAttributes[key]
          // Match if the attribute value is in the list, OR if attribute is "/" (root population matches all)
          val matches = attrValue in values || attrValue == "/"
          log.debug("  Condition '$key IN': expected=$values, actual='$attrValue', matches=$matches")
          matches
        }

        condition.contains(" = ") -> {
          val parts = condition.split(" = ")
          if (parts.size == 2) {
            val key = parts[0].trim()
            val value = parts[1].trim()
            val attrValue = execution.searchAttributes[key]
            val matches = attrValue == value || attrValue == value.toBooleanStrictOrNull().toString()
            log.debug("  Condition '$key =': expected='$value', actual='$attrValue', matches=$matches")
            matches
          } else true
        }

        else -> {
          log.debug("  Condition (unknown): '$condition', matches=true")
          true
        }
      }
      result
    }
  }

  private fun extractValue(condition: String): String {
    return condition.substringAfter("'").substringBefore("'")
  }
}

/**
 * gRPC client interceptor that tracks workflow starts and implements ListWorkflowExecutions.
 */
class WorkflowTrackingClientInterceptor(
  private val tracker: WorkflowExecutionTracker
) : ClientInterceptor {
  companion object {
    private val log = LoggerFactory.getLogger(WorkflowTrackingClientInterceptor::class.java)
  }

  override fun <ReqT, RespT> interceptCall(
    method: MethodDescriptor<ReqT, RespT>,
    callOptions: CallOptions,
    next: Channel
  ): ClientCall<ReqT, RespT> {
    log.info(">>> Intercepting gRPC call: {}", method.fullMethodName)

    // Intercept StartWorkflowExecution to track workflows
    if (method.fullMethodName == "temporal.api.workflowservice.v1.WorkflowService/StartWorkflowExecution") {
      return object : ForwardingClientCall.SimpleForwardingClientCall<ReqT, RespT>(next.newCall(method, callOptions)) {
        private var workflowRequest: StartWorkflowExecutionRequest? = null

        override fun sendMessage(message: ReqT) {
          if (message is StartWorkflowExecutionRequest) {
            workflowRequest = message
          }
          super.sendMessage(message)
        }

        override fun start(responseListener: Listener<RespT>, headers: Metadata) {
          val trackingListener =
            object : ForwardingClientCallListener.SimpleForwardingClientCallListener<RespT>(responseListener) {
              override fun onMessage(message: RespT) {
                // Track the workflow execution
                if (workflowRequest != null && message is StartWorkflowExecutionResponse) {
                  val searchAttrs = mutableMapOf<String, String>()
                  // Extract search attributes if available
                  try {
                    if (workflowRequest!!.hasSearchAttributes()) {
                      workflowRequest!!.searchAttributes.indexedFieldsMap.forEach { (key, payload) ->
                        searchAttrs[key] = payload.data.toStringUtf8()
                      }
                    }
                  } catch (e: Exception) {
                    // Ignore if we can't extract search attributes
                  }
                  tracker.track(
                    workflowId = workflowRequest!!.workflowId,
                    runId = message.runId,
                    workflowType = workflowRequest!!.workflowType.name,
                    searchAttributes = searchAttrs
                  )
                }
                super.onMessage(message)
              }
            }
          super.start(trackingListener, headers)
        }
      } as ClientCall<ReqT, RespT>
    }

    // Intercept RespondWorkflowTaskCompleted to track child workflows and search attribute updates
    if (method.fullMethodName == "temporal.api.workflowservice.v1.WorkflowService/RespondWorkflowTaskCompleted") {
      return object : ForwardingClientCall.SimpleForwardingClientCall<ReqT, RespT>(next.newCall(method, callOptions)) {
        override fun sendMessage(message: ReqT) {
          if (message is RespondWorkflowTaskCompletedRequest && message.commandsCount > 0) {
            message.commandsList.forEach { command ->
              // Track search attribute updates (for ALL workflows, including child workflows)
              if (command.hasUpsertWorkflowSearchAttributesCommandAttributes()) {
                val attrs = command.upsertWorkflowSearchAttributesCommandAttributes
                val searchAttrs = mutableMapOf<String, String>()
                attrs.searchAttributes.indexedFieldsMap.forEach { (key, payload) ->
                  try {
                    // Parse the payload to extract the actual value
                    val data = payload.data.toStringUtf8()
                    // Search attributes are JSON-encoded, extract the actual value
                    searchAttrs[key] = when {
                      data.contains("\"true\"") || data.contains("true") -> "true"
                      data.contains("\"false\"") || data.contains("false") -> "false"
                      data.startsWith("\"") && data.endsWith("\"") -> data.substring(1, data.length - 1)
                      else -> data.trim('"').trim()
                    }
                    log.debug("Search attribute upsert command: $key = ${searchAttrs[key]}")
                  } catch (e: Exception) {
                    log.debug("Failed to parse search attribute $key", e)
                  }
                }
                // Update all tracked workflows of type FederatedIterationWorkflow
                // since we don't have direct access to workflow ID in the request
                tracker.updateAllIterationWorkflows(searchAttrs)
              }
            }
          }
          super.sendMessage(message)
        }
      } as ClientCall<ReqT, RespT>
    }

    // Intercept ListWorkflowExecutions to filter by search attributes
    if (method.fullMethodName.contains("ListWorkflowExecutions")) {
      log.info("!!! MATCHED ListWorkflowExecutions, creating filtering interceptor")
      return object : ForwardingClientCall.SimpleForwardingClientCall<ReqT, RespT>(next.newCall(method, callOptions)) {
        private var listRequest: ListWorkflowExecutionsRequest? = null

        override fun sendMessage(message: ReqT) {
          if (message is ListWorkflowExecutionsRequest) {
            listRequest = message
            log.info(">>> Captured query: {}", message.query)
          }
          super.sendMessage(message)
        }

        override fun start(responseListener: Listener<RespT>, headers: Metadata) {
          val filteringListener = object : ForwardingClientCallListener.SimpleForwardingClientCallListener<RespT>(responseListener) {
            override fun onMessage(message: RespT) {
              if (message is ListWorkflowExecutionsResponse && listRequest != null) {
                log.info(">>> TestServer returned {} executions", message.executionsCount)
                // Filter executions based on our tracked search attributes
                val filtered = message.executionsList.filter { exec ->
                  val tracked = tracker.executions[exec.execution.workflowId]
                  if (tracked != null) {
                    // We have search attributes for this workflow, check if it matches
                    val matches = tracker.matchesQuery(tracked, listRequest!!.query)
                    log.info(">>> Workflow {} matches query: {}", exec.execution.workflowId, matches)
                    matches
                  } else {
                    // No tracking info, include it (parent workflows)
                    log.info(">>> Workflow {} not tracked, including", exec.execution.workflowId)
                    true
                  }
                }

                val filteredResponse = ListWorkflowExecutionsResponse.newBuilder()
                  .addAllExecutions(filtered)
                  .build()

                log.info(">>> Delivering filtered response with {} executions (filtered from {})",
                  filteredResponse.executionsCount, message.executionsCount)
                @Suppress("UNCHECKED_CAST")
                super.onMessage(filteredResponse as RespT)
              } else {
                super.onMessage(message)
              }
            }
          }
          super.start(filteringListener, headers)
        }
      } as ClientCall<ReqT, RespT>
    }

    return next.newCall(method, callOptions)
  }
}
