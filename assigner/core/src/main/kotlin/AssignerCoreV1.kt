package org.jetbrains.ifed.assigner.core

import com.google.protobuf.duration
import com.google.protobuf.kotlin.toByteString
import io.temporal.client.WorkflowClient
import io.temporal.client.WorkflowOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.io.bytestring.ByteString
import org.jetbrains.ifed.artifactStorage.api.*
import org.jetbrains.ifed.artifactStorage.factory.createArtifactStorage
import org.jetbrains.ifed.assigner.api.http.*
import org.jetbrains.ifed.assigner.api.proto.*
import org.jetbrains.ifed.assigner.api.proto.PopulationEligibilitySpec.TaskInfo.TaskAssignmentMode
import org.jetbrains.ifed.assigner.api.proto.PopulationEligibilitySpecKt.taskInfo
import org.jetbrains.ifed.assigner.api.proto.ResourceKt.inlineResource
import org.jetbrains.ifed.assigner.api.proto.TaskAssignmentKt.aggregationInfo
import org.jetbrains.ifed.assigner.api.temporal.AgentSessionWorkflow
import org.jetbrains.ifed.assigner.api.temporal.Constants.Companion.ASSIGNMENT_TASK_QUEUE
import org.jetbrains.ifed.engine.api.ExecutionEngineType
import org.jetbrains.ifed.population.Version
import org.slf4j.LoggerFactory.getLogger
import java.time.Duration
import java.util.*
import kotlin.io.encoding.Base64

data class AssignerCoreV1Context(
  val agentCallbackEndpoint: String = "",
  val storageMirror: String? = null,
  val storageMirrorAgent: String? = null,
  val startToAssignTimeout: Duration = Duration.ofMinutes(1),
  val assignToSubmitTimeout: Duration = Duration.ofMinutes(10), // todo: make better, it depends of the task size

  val acceptTimeout: Duration = Duration.ofSeconds(0),
  val rejectTimeout: Duration = Duration.ofSeconds(0),
)

const val STORAGE_SPEC_HEADER = "StorageSpec"
const val TIMEOUT_JITTER = 0.2

// todo: move interface to api
class AssignerCoreV1(
  private val ctx: AssignerCoreV1Context,
  private val client: WorkflowClient
) {
  companion object {
    private val log = getLogger(AssignerCoreV1::class.java)
  }

  private val search = IterationSearch(client)

  suspend fun requestEligibleTasks(request: EligibilityEvalTaskRequest): EligibilityEvalTaskResponse {
    val populations = IterationSearch.expandPopulation(request.populationName)
    if (populations.isEmpty()) {
      log.debug("Rejection: no population set")
      return reject(RejectionReason.Enum.UNKNOWN)
    }

    val query = IterationSearch.makeQuery(populations)
    val agentVersion = Version.parse(request.clientVersion.versionCode)
    val agentId = UUID.randomUUID().toString()
    val engines = setOf(ExecutionEngineType.TFF, ExecutionEngineType.JSON)
    val agentTasks = search.searchAgentTasks(query, agentVersion, request.populationName, agentId, engines)
    if (agentTasks.isEmpty()) {
      log.debug("Rejection: no tasks found for {}", request.populationName)
      return reject(RejectionReason.Enum.NO_TASK_AVAILABLE)
    }

    // todo: protect from DDoS
    startAgentSessionWorkflow(agentId, agentTasks)
    return eligibilityEvalTaskResponse {
      sessionId = agentId
      retryWindowIfAccepted = retryWindow {
        delayMin = duration { seconds = ctx.acceptTimeout.seconds }
        delayMax = duration { seconds = ctx.acceptTimeout.withJitter().seconds }
      }
      taskAssignmentForwardingInfo = forwardingInfo {
        targetUriPrefix = ctx.agentCallbackEndpoint
      }
      eligibilityEvalTask = eligibilityEvalTask {
        populationEligibilitySpec = resource {
          inlineResource = inlineResource {
            data = makeEligibilitySpec(agentTasks).toByteString()
          }
        }
      }
    }
  }

  suspend fun assignTasks(request: PerformMultipleTaskAssignmentsRequest): PerformMultipleTaskAssignmentsResponse {
    val session = client.newWorkflowStub(
      AgentSessionWorkflow::class.java,
      request.sessionId
    )

    session.assign(AgentAssignmentFcp(request.taskNamesList))
    val sessionTasks = withContext(Dispatchers.IO) {
      session.getTasks(AgentSessionTaskSelector(request.taskNamesList))
    }

    return performMultipleTaskAssignmentsResponse {
      sessionTasks.tasks.forEach { task ->
        val storage = createArtifactStorage(task.storage, ctx.storageMirrorAgent)
        log.debug(
          "Providing to agent plan: '${task.plan.path}' and checkpoint: " +
            "'${task.sourceCheckpoint.path}'"
        )
        taskAssignments.add(
          taskAssignment {
            aggregationDataForwardingInfo = forwardingInfo { targetUriPrefix = ctx.agentCallbackEndpoint }
            // @note: for client diffP use another one, get from a task
            aggregationInfo = aggregationInfo {}
            sessionId = request.sessionId
            aggregationId = request.sessionId
            // todo: generate short-lived JWT token for current session + task + iteration
            authorizationToken = task.taskId
            taskName = task.taskId
            plan = toSource(task.plan, storage)
            initCheckpoint = toSource(task.sourceCheckpoint, storage)
          }
        )
      }
    }
  }

  suspend fun startDataUpload(request: StartAggregationDataUploadRequest): StartAggregationDataUploadResponse {
    val sessionId = request.aggregationId
    // todo: make authorizationToken as JWT, here: validate & extract taskId from it
    val taskId = request.authorizationToken
    val session = client.newWorkflowStub(AgentSessionWorkflow::class.java, sessionId)
    val task = withContext(Dispatchers.IO) {
      session.getTasks(AgentSessionTaskSelector(listOf(taskId))).tasks.let {
        it.singleOrNull() ?: throw IllegalArgumentException("No task found for $taskId in $sessionId")
      }
    }

    return startAggregationDataUploadResponse {
      aggregationProtocolForwardingInfo = forwardingInfo { targetUriPrefix = ctx.agentCallbackEndpoint }
      resource = toTarget(task.targetCheckpointDeprecated, task.storage)
      clientToken = taskId
    }
  }

  fun submitTaskResult(request: SubmitAggregationResultRequest) {
    val sessionId = request.aggregationId
    // todo: make clientToken as JWT, here: validate & extract taskId from it
    val taskId = request.clientToken
    val session = client.newWorkflowStub(AgentSessionWorkflow::class.java, sessionId)
    session.submit(TaskSubmission(taskId = taskId))
  }

  fun abortTask(request: AbortAggregationRequest) {
    // todo: implement
    log.debug("Aborting agent session: ${request.aggregationId}: not implemented yet")
  }

  fun upload(path: String, data: ByteString, storageSpecBytes: ByteArray) {
    val spec = ArtifactStorageSpec.decode(Base64.decode(storageSpecBytes))
    log.debug("Uploading artifact {} to {}", path, spec)
    val storage = createArtifactStorage(spec, ctx.storageMirror)
    runBlocking {
      val result = storage.write(path, data)
      log.debug("upload result: {}", result)
    }
  }

  private fun reject(r: RejectionReason.Enum) = eligibilityEvalTaskResponse {
    retryWindowIfRejected = retryWindow {
      delayMin = duration { seconds = ctx.rejectTimeout.seconds }
      delayMax = duration { seconds = ctx.rejectTimeout.withJitter().seconds }
    }
    rejectionInfo = rejectionInfo {
      reason = r
    }
  }

  private fun Duration.withJitter() = Duration.ofSeconds((seconds * (1 + TIMEOUT_JITTER)).toLong())

  private fun startAgentSessionWorkflow(agentId: String, tasks: List<AgentTask>) {
    val context = AgentSessionContext(
      eligibleTasks = tasks,
      startToAssignTimeout = ctx.startToAssignTimeout,
      assignToSubmitTimeout = ctx.assignToSubmitTimeout,
    )

    WorkflowClient.start {
      val options = WorkflowOptions.newBuilder()
        .setTaskQueue(ASSIGNMENT_TASK_QUEUE)
        .setWorkflowId(agentId)
        .build()
      client.newWorkflowStub(AgentSessionWorkflow::class.java, options).execute(context)
    }
  }

  private fun makeEligibilitySpec(agentTasks: List<AgentTask>) = populationEligibilitySpec {
    agentTasks.forEachIndexed { index, task ->
      val policyStartIndex = eligibilityPolicies.size
      task.policy.assignSeparation?.let { policy ->
        eligibilityPolicies.add(eligibilityPolicyEvalSpec {
          name = "MinimumSeparationPolicy-${index}"
          minSepPolicy = minimumSeparationPolicy {
            currentIndex = task.iterationNumber
            minimumSeparation = policy.iterationDelta
          }
        })
      }

      task.policy.dataAvailability?.let { policy ->
        eligibilityPolicies.add(eligibilityPolicyEvalSpec {
          name = "DataAvailabilityPolicy-${index}"
          dataAvailabilityPolicy = dataAvailabilityPolicy {
            minExampleCount = policy.minCount
            selector = exampleSelector {
              collectionUri = "app://${policy.dataset.app}/${policy.dataset.name}"
            }
          }
        })
      }

      val policyEndIndex = eligibilityPolicies.size
      taskInfo.add(taskInfo {
        taskName = task.taskId
        taskAssignmentMode = TaskAssignmentMode.TASK_ASSIGNMENT_MODE_MULTIPLE
        eligibilityPolicyIndices.addAll(policyStartIndex until policyEndIndex)
      })
    }
  }

  private fun toSource(ref: ArtifactReference, storage: ArtifactStorage) = resource {
    val access = storage.readAccess(ref)
    when (access.type) {
      ArtifactReadAccessType.CONTENT -> inlineResource = inlineResource {
        data = access.target.toByteArray().toByteString()
      }

      ArtifactReadAccessType.URL -> uri = access.target
    }
  }

  private fun toTarget(path: String, storageSpec: ArtifactStorageSpec) = byteStreamResource {
    // @note prefix "/upload/v1/media/" is always applied to the target result by the client
    // <targetUriPrefix>/upload/v1/media/<resourceName>
    val storage = createArtifactStorage(storageSpec, ctx.storageMirror)
    val access = storage.writeAccess(path)
    dataUploadForwardingInfo = forwardingInfo {
      // todo: support gcs direct access
      targetUriPrefix = ctx.agentCallbackEndpoint
      extraRequestHeaders.putAll(
        mapOf(
          STORAGE_SPEC_HEADER to Base64.encode(storageSpec.encode())
        )
      )
    }

    resourceName = access.resource
  }
}
