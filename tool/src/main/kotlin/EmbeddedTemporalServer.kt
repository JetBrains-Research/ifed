package org.jetbrains.ifed.tool

import com.google.protobuf.ByteString
import io.grpc.*
import io.grpc.Status
import io.temporal.api.enums.v1.IndexedValueType
import io.temporal.api.enums.v1.WorkflowExecutionStatus
import io.temporal.api.operatorservice.v1.AddSearchAttributesRequest
import io.temporal.api.operatorservice.v1.OperatorServiceGrpc
import io.temporal.api.workflow.v1.WorkflowExecutionInfo
import io.temporal.api.workflowservice.v1.ListWorkflowExecutionsRequest
import io.temporal.api.workflowservice.v1.ListWorkflowExecutionsResponse
import io.temporal.api.workflowservice.v1.PollWorkflowTaskQueueResponse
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

  // Enable time-skipping (true) for faster test execution
  // The TestServer will automatically advance time when workflows are waiting
  private val testServer: TestServer.InProcessTestServer = TestServer.createServer(true, System.currentTimeMillis())
  private val tracker = WorkflowExecutionTracker()

  private val managedChannel: ManagedChannel = testServer.channel

  init {
    // Register custom search attributes
    registerSearchAttributes()
  }

  private fun registerSearchAttributes() {
    log.info("Registering custom search attributes...")
    try {
      val operatorStub = OperatorServiceGrpc.newBlockingStub(managedChannel)
      val request = AddSearchAttributesRequest.newBuilder()
        .setNamespace("default")
        .putSearchAttributes("Population", IndexedValueType.INDEXED_VALUE_TYPE_KEYWORD)
        .putSearchAttributes("Assignable", IndexedValueType.INDEXED_VALUE_TYPE_BOOL)
        .build()
      operatorStub.addSearchAttributes(request)
      log.info("Custom search attributes registered successfully")
    } catch (e: Exception) {
      log.warn("Failed to register search attributes (may already exist): {}", e.message)
    }
  }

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

  // Maps task tokens to workflow IDs for tracking which workflow is executing commands
  private val taskTokenToWorkflowId = ConcurrentHashMap<ByteString, String>()

  data class TrackedExecution(
    val workflowId: String,
    val runId: String,
    val workflowType: String,
    val searchAttributes: Map<String, String>
  )

  fun registerTaskToken(taskToken: ByteString, workflowId: String) {
    taskTokenToWorkflowId[taskToken] = workflowId
    log.debug("Registered task token for workflow: {}", workflowId)
  }

  fun getWorkflowIdForTaskToken(taskToken: ByteString): String? {
    return taskTokenToWorkflowId[taskToken]
  }

  fun track(
    workflowId: String,
    runId: String,
    workflowType: String,
    searchAttributes: Map<String, String> = emptyMap()
  ) {
    log.info("Tracking workflow: id={}, type={}, attrs={}", workflowId, workflowType, searchAttributes)
    executions[workflowId] = TrackedExecution(workflowId, runId, workflowType, searchAttributes)
  }

  fun updateSearchAttributes(workflowId: String, searchAttributes: Map<String, String>) {
    val existing = executions[workflowId]
    if (existing != null) {
      val updatedAttrs = existing.searchAttributes.toMutableMap()
      updatedAttrs.putAll(searchAttributes)
      executions[workflowId] = existing.copy(searchAttributes = updatedAttrs)
      log.debug("Updated search attributes for workflow {}: {}", workflowId, updatedAttrs)
    } else {
      log.warn("Cannot update search attributes: workflow {} not found", workflowId)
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
    // Only log non-polling calls to reduce noise
    if (!method.fullMethodName.contains("Poll")) {
      log.debug(">>> Intercepting gRPC call: {}", method.fullMethodName)
    }

    // Intercept PollWorkflowTaskQueue to register task tokens with workflow IDs
    if (method.fullMethodName == "temporal.api.workflowservice.v1.WorkflowService/PollWorkflowTaskQueue") {
      return object : ForwardingClientCall.SimpleForwardingClientCall<ReqT, RespT>(next.newCall(method, callOptions)) {
        override fun start(responseListener: Listener<RespT>, headers: Metadata) {
          val trackingListener =
            object : ForwardingClientCallListener.SimpleForwardingClientCallListener<RespT>(responseListener) {
              override fun onMessage(message: RespT) {
                if (message is PollWorkflowTaskQueueResponse && message.hasWorkflowExecution()) {
                  val workflowId = message.workflowExecution.workflowId
                  val taskToken = message.taskToken
                  if (!taskToken.isEmpty) {
                    tracker.registerTaskToken(taskToken, workflowId)
                  }
                }
                super.onMessage(message)
              }
            }
          super.start(trackingListener, headers)
        }
      } as ClientCall<ReqT, RespT>
    }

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
            // Get the workflow ID from the task token
            val workflowId = tracker.getWorkflowIdForTaskToken(message.taskToken)

            message.commandsList.forEach { command ->
              // Track child workflow starts
              if (command.hasStartChildWorkflowExecutionCommandAttributes()) {
                val attrs = command.startChildWorkflowExecutionCommandAttributes
                val childWorkflowId = attrs.workflowId
                val childWorkflowType = attrs.workflowType.name
                val childSearchAttrs = mutableMapOf<String, String>()

                try {
                  if (attrs.hasSearchAttributes()) {
                    attrs.searchAttributes.indexedFieldsMap.forEach { (key, payload) ->
                      childSearchAttrs[key] = parseSearchAttributeValue(payload.data.toStringUtf8())
                    }
                  }
                } catch (e: Exception) {
                  log.debug("Failed to extract child workflow search attributes", e)
                }

                log.info("Tracking child workflow: id={}, type={}", childWorkflowId, childWorkflowType)
                // Note: runId will be filled in later when we see the actual start
                tracker.track(
                  workflowId = childWorkflowId,
                  runId = "", // Will be available from DescribeWorkflowExecution if needed
                  workflowType = childWorkflowType,
                  searchAttributes = childSearchAttrs
                )
              }

              // Track search attribute updates for the specific workflow
              if (command.hasUpsertWorkflowSearchAttributesCommandAttributes()) {
                val attrs = command.upsertWorkflowSearchAttributesCommandAttributes
                val searchAttrs = mutableMapOf<String, String>()
                attrs.searchAttributes.indexedFieldsMap.forEach { (key, payload) ->
                  try {
                    searchAttrs[key] = parseSearchAttributeValue(payload.data.toStringUtf8())
                    log.debug("Search attribute upsert for workflow {}: {} = {}", workflowId, key, searchAttrs[key])
                  } catch (e: Exception) {
                    log.debug("Failed to parse search attribute $key", e)
                  }
                }

                if (workflowId != null) {
                  tracker.updateSearchAttributes(workflowId, searchAttrs)
                } else {
                  log.warn("Cannot update search attributes: no workflow ID for task token")
                }
              }
            }
          }
          super.sendMessage(message)
        }
      } as ClientCall<ReqT, RespT>
    }

    // Intercept ListWorkflowExecutions - implement it ourselves since TestServer doesn't support it
    if (method.fullMethodName.contains("ListWorkflowExecutions")) {
      log.info("!!! MATCHED ListWorkflowExecutions, implementing custom handler")
      return object : ClientCall<ReqT, RespT>() {
        private var listener: Listener<RespT>? = null
        private var listRequest: ListWorkflowExecutionsRequest? = null

        override fun start(responseListener: Listener<RespT>, headers: Metadata) {
          this.listener = responseListener
        }

        override fun request(numMessages: Int) {
          // No-op for unary call
        }

        override fun cancel(message: String?, cause: Throwable?) {
          listener?.onClose(Status.CANCELLED.withDescription(message).withCause(cause), Metadata())
        }

        override fun halfClose() {
          try {
            if (listRequest == null) {
              listener?.onClose(Status.INTERNAL.withDescription("No request captured"), Metadata())
              return
            }

            log.info(">>> Processing query: {}", listRequest!!.query)

            // Get matching executions from our tracker
            val matchedExecutions = tracker.list(listRequest!!.query)
            log.info(">>> Found {} matching executions in tracker", matchedExecutions.size)

            // Build WorkflowExecutionInfo for each matched execution
            val executionInfos = matchedExecutions.map { tracked ->
              WorkflowExecutionInfo.newBuilder()
                .setExecution(
                  ProtoWorkflowExecution.newBuilder()
                    .setWorkflowId(tracked.workflowId)
                    .setRunId(tracked.runId)
                    .build()
                )
                .setType(io.temporal.api.common.v1.WorkflowType.newBuilder().setName(tracked.workflowType).build())
                .setStatus(WorkflowExecutionStatus.WORKFLOW_EXECUTION_STATUS_RUNNING)
                .build()
            }

            val response = ListWorkflowExecutionsResponse.newBuilder()
              .addAllExecutions(executionInfos)
              .build()

            log.info(">>> Delivering response with {} executions", response.executionsCount)

            @Suppress("UNCHECKED_CAST")
            listener?.onMessage(response as RespT)
            listener?.onClose(Status.OK, Metadata())
          } catch (e: Exception) {
            log.error("Error processing ListWorkflowExecutions", e)
            listener?.onClose(Status.INTERNAL.withDescription("Error: ${e.message}").withCause(e), Metadata())
          }
        }

        override fun sendMessage(message: ReqT) {
          if (message is ListWorkflowExecutionsRequest) {
            listRequest = message
            log.info(">>> Captured query: {}", message.query)
          }
        }
      } as ClientCall<ReqT, RespT>
    }

    return next.newCall(method, callOptions)
  }

  private fun parseSearchAttributeValue(data: String): String {
    return when {
      data.contains("\"true\"") || data == "true" -> "true"
      data.contains("\"false\"") || data == "false" -> "false"
      data.startsWith("\"") && data.endsWith("\"") -> data.substring(1, data.length - 1)
      else -> data.trim('"').trim()
    }
  }
}
