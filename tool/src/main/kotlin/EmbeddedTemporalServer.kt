package org.jetbrains.ifed.tool

import com.google.protobuf.ByteString
import io.grpc.*
import io.grpc.Status
import io.temporal.api.common.v1.WorkflowType
import io.temporal.api.enums.v1.IndexedValueType
import io.temporal.api.enums.v1.WorkflowExecutionStatus
import io.temporal.api.operatorservice.v1.AddSearchAttributesRequest
import io.temporal.api.operatorservice.v1.OperatorServiceGrpc
import io.temporal.api.workflow.v1.WorkflowExecutionInfo
import io.temporal.api.workflowservice.v1.*
import io.temporal.client.WorkflowClient
import io.temporal.serviceclient.WorkflowServiceStubs
import io.temporal.serviceclient.WorkflowServiceStubsOptions
import io.temporal.testserver.TestServer
import org.jetbrains.ifed.tool.EmbeddedTemporalServer.Companion.log
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.util.concurrent.ConcurrentHashMap
import io.temporal.api.common.v1.WorkflowExecution as ProtoWorkflowExecution

class EmbeddedTemporalServer : AutoCloseable {
  companion object {
    val log: Logger = LoggerFactory.getLogger(EmbeddedTemporalServer::class.java)
  }

  private val testServer: TestServer.InProcessTestServer = TestServer.createServer(true, System.currentTimeMillis())
  private val tracker = WorkflowExecutionTracker()

  private val managedChannel: ManagedChannel = testServer.channel

  init {
    registerSearchAttributes()
  }

  private fun registerSearchAttributes() {
    try {
      val operatorStub = OperatorServiceGrpc.newBlockingStub(managedChannel)
      val request = AddSearchAttributesRequest.newBuilder()
        .setNamespace("default")
        .putSearchAttributes("Population", IndexedValueType.INDEXED_VALUE_TYPE_KEYWORD)
        .putSearchAttributes("Assignable", IndexedValueType.INDEXED_VALUE_TYPE_BOOL)
        .build()
      operatorStub.addSearchAttributes(request)
    } catch (e: Exception) {
      log.error("Failed to register search attributes", e)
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
    serviceStubs.shutdown()
    testServer.close()
    managedChannel.shutdownNow()
    // Temporal test server spawns non-daemon gRPC threads that block on TaskQueue poll.
    // These don't respond to close/shutdown, so we interrupt them and mark as daemon.
    Thread.getAllStackTraces().keys
      .filter { it.name.startsWith("grpc-default-executor") && !it.isDaemon }
      .forEach {
        it.isDaemon = true
        it.interrupt()
      }
  }
}

class WorkflowExecutionTracker {
  val executions = ConcurrentHashMap<String, TrackedExecution>()
  private val taskTokenToWorkflowId = ConcurrentHashMap<ByteString, String>()

  data class TrackedExecution(
    val workflowId: String,
    val runId: String,
    val workflowType: String,
    val searchAttributes: Map<String, String>
  )

  fun registerTaskToken(taskToken: ByteString, workflowId: String) {
    taskTokenToWorkflowId[taskToken] = workflowId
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
    executions[workflowId] = TrackedExecution(workflowId, runId, workflowType, searchAttributes)
  }

  fun updateSearchAttributes(workflowId: String, searchAttributes: Map<String, String>) {
    val existing = executions[workflowId]
    if (existing != null) {
      val updatedAttrs = existing.searchAttributes.toMutableMap()
      updatedAttrs.putAll(searchAttributes)
      executions[workflowId] = existing.copy(searchAttributes = updatedAttrs)
    }
  }

  fun list(query: String): List<TrackedExecution> {
    if (query.isBlank()) return executions.values.toList()
    return executions.values.filter { matchesQuery(it, query) }
  }

  fun matchesQuery(execution: TrackedExecution, query: String): Boolean {
    val conditions = query.split("AND").map { it.trim() }

    return conditions.all { condition ->
      when {
        condition.contains("WorkflowType") -> {
          val type = extractValue(condition)
          execution.workflowType == type
        }

        condition.contains("ExecutionStatus") -> {
          val expected = extractValue(condition)
          expected == "Running"
        }

        condition.contains(" IN ") -> {
          val key = condition.substringBefore(" IN ").trim()
          val valuesStr = condition.substringAfter("(").substringBefore(")").trim()
          val values = valuesStr.split(",").map { it.trim().trim('\'') }
          val attrValue = execution.searchAttributes[key]
          attrValue in values || attrValue == "/"
        }

        condition.contains(" = ") -> {
          val parts = condition.split(" = ")
          if (parts.size == 2) {
            val key = parts[0].trim()
            val value = parts[1].trim()
            val attrValue = execution.searchAttributes[key]
            attrValue == value || attrValue == value.toBooleanStrictOrNull().toString()
          } else true
        }

        else -> false
      }
    }
  }

  private fun extractValue(condition: String): String {
    return condition.substringAfter("'").substringBefore("'")
  }
}

class WorkflowTrackingClientInterceptor(
  private val tracker: WorkflowExecutionTracker
) : ClientInterceptor {
  override fun <ReqT, RespT> interceptCall(
    method: MethodDescriptor<ReqT, RespT>,
    callOptions: CallOptions,
    next: Channel
  ): ClientCall<ReqT, RespT> {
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
                if (workflowRequest != null && message is StartWorkflowExecutionResponse) {
                  val searchAttrs = mutableMapOf<String, String>()
                  try {
                    if (workflowRequest!!.hasSearchAttributes()) {
                      workflowRequest!!.searchAttributes.indexedFieldsMap.forEach { (key, payload) ->
                        searchAttrs[key] = payload.data.toStringUtf8()
                      }
                    }
                  } catch (e: Exception) {
                    log.error("Failed to extract search attributes from workflow request", e)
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
    if (method.fullMethodName == "temporal.api.workflowservice.v1.WorkflowService/RespondWorkflowTaskCompleted") {
      return object : ForwardingClientCall.SimpleForwardingClientCall<ReqT, RespT>(next.newCall(method, callOptions)) {
        override fun sendMessage(message: ReqT) {
          if (message is RespondWorkflowTaskCompletedRequest && message.commandsCount > 0) {
            val workflowId = tracker.getWorkflowIdForTaskToken(message.taskToken)

            message.commandsList.forEach { command ->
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
                  log.error("Failed to extract search attributes from workflow request", e)
                }

                tracker.track(
                  workflowId = childWorkflowId,
                  runId = "",
                  workflowType = childWorkflowType,
                  searchAttributes = childSearchAttrs
                )
              }

              if (command.hasUpsertWorkflowSearchAttributesCommandAttributes()) {
                val attrs = command.upsertWorkflowSearchAttributesCommandAttributes
                val searchAttrs = mutableMapOf<String, String>()
                attrs.searchAttributes.indexedFieldsMap.forEach { (key, payload) ->
                  try {
                    searchAttrs[key] = parseSearchAttributeValue(payload.data.toStringUtf8())
                  } catch (e: Exception) {
                    log.error("Failed to parse search attribute value", e)
                  }
                }

                if (workflowId != null) {
                  tracker.updateSearchAttributes(workflowId, searchAttrs)
                }
              }
            }
          }
          super.sendMessage(message)
        }
      } as ClientCall<ReqT, RespT>
    }
    if (method.fullMethodName.contains("ListWorkflowExecutions")) {
      return object : ClientCall<ReqT, RespT>() {
        private var listener: Listener<RespT>? = null
        private var listRequest: ListWorkflowExecutionsRequest? = null

        override fun start(responseListener: Listener<RespT>, headers: Metadata) {
          this.listener = responseListener
        }

        override fun request(numMessages: Int) {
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

            val matchedExecutions = tracker.list(listRequest!!.query)

            val executionInfos = matchedExecutions.map { tracked ->
              WorkflowExecutionInfo.newBuilder()
                .setExecution(
                  ProtoWorkflowExecution.newBuilder()
                    .setWorkflowId(tracked.workflowId)
                    .setRunId(tracked.runId)
                    .build()
                )
                .setType(WorkflowType.newBuilder().setName(tracked.workflowType).build())
                .setStatus(WorkflowExecutionStatus.WORKFLOW_EXECUTION_STATUS_RUNNING)
                .build()
            }

            val response = ListWorkflowExecutionsResponse.newBuilder()
              .addAllExecutions(executionInfos)
              .build()

            @Suppress("UNCHECKED_CAST")
            listener?.onMessage(response as RespT)
            listener?.onClose(Status.OK, Metadata())
          } catch (e: Exception) {
            listener?.onClose(Status.INTERNAL.withDescription("Error: ${e.message}").withCause(e), Metadata())
          }
        }

        override fun sendMessage(message: ReqT) {
          if (message is ListWorkflowExecutionsRequest) {
            listRequest = message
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
