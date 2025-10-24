package org.jetbrains.ifed.tasker.temporal

import io.temporal.activity.ActivityInterface
import io.temporal.common.SearchAttributeKey
import io.temporal.common.SearchAttributeUpdate
import io.temporal.common.SearchAttributes
import io.temporal.workflow.*
import org.jetbrains.ifed.tasker.api.proto.*
import java.time.Duration

// todo: different queues for different workers
const val TASK_QUEUE = "tasker-task-queue"

// todo: place with impl, the same for activity
// Workflow interface - defines the orchestration
@WorkflowInterface
interface ComputationTaskWorkflow {
    @WorkflowMethod
    fun execute(task: ComputationTask): ComputationTaskResult
}

@WorkflowInterface
interface ComputationIterationWorkflow {
    @WorkflowMethod
    fun execute(iteration: ComputationIteration): ComputationIterationResult

    @SignalMethod
    fun assignAgent(id: String)

    @SignalMethod
    fun submitAgent(id: String)
}

@WorkflowInterface
interface AgentAssignmentWorkflow {
    @WorkflowMethod
    fun execute(assignment: AgentAssignment): AgentAssignmentResult

    @SignalMethod
    fun perform(performance: AgentPerformance)

    @SignalMethod
    fun submit(submission: AgentSubmission)
}

@WorkflowInterface
interface CheckpointAggregationWorkflow {
    @WorkflowMethod
    fun execute(spec: CheckpointAggregation): CheckpointAggregationResult
}

@ActivityInterface
interface ComputationActivity {
    fun startIteration(spec: ComputationIteration): ComputationIterationStatus
    fun tryIterationResult(iterationId: String): ComputationIterationResult?
}

@ActivityInterface
interface AgentAssignmentActivity {
    fun broadcastAssign(query: ComputationIterationQuery): List<ComputationIterationStatus>
}

val assignableKey: SearchAttributeKey<Boolean> = SearchAttributeKey.forBoolean("assignable")
/*
temporal operator search-attribute create \
  --name PopulationId --type Keyword \
  --name IterationNumber --type Int \
  --name TaskStatus --type Keyword
 */

// todo: handle cancels -- remove artifacts
class ComputationTaskWorkflowImpl : ComputationTaskWorkflow {
    companion object {
        private val log = Workflow.getLogger(ComputationTaskWorkflowImpl::class.java)
    }

    override fun execute(task: ComputationTask): ComputationTaskResult {
        var currentCheckpoint = task.computation.sourceCheckpoint
        val thisWorkflowId = Workflow.getInfo().workflowId
        for (i in 1..task.iterationCount) {
            val iterationWorkflow = Workflow.newChildWorkflowStub(
                ComputationIterationWorkflow::class.java,
                ChildWorkflowOptions.newBuilder()
                    .setTaskQueue(TASK_QUEUE)
                    .setTypedSearchAttributes(
                        SearchAttributes.newBuilder()
                            .set(assignableKey, true)
                            .build()
                    )
                    .build()
            )
            val iterationComputation = task.computation.toBuilder()
                .setSourceCheckpoint(currentCheckpoint)
                .build()

            val iterationResult = iterationWorkflow.execute(computationIteration {
                taskId = thisWorkflowId
                iterationNumber = i
                population = task.population
                computation = iterationComputation
            })

            currentCheckpoint = iterationResult.targetCheckpoint
        }

        return computationTaskResult {
            targetCheckpoint = currentCheckpoint
        }
    }
}

// todo: figure out run-as-new, use Workflow.continueAsNew(signals);
// todo: make a state with signal queues, save/restore state
class ComputationIterationWorkflowImpl : ComputationIterationWorkflow {
    companion object {
        private val log = Workflow.getLogger(ComputationIterationWorkflowImpl::class.java)
    }

    private val assignmentQueue = Workflow.newWorkflowQueue<String>(Int.MAX_VALUE)
    private val submissionQueue = Workflow.newWorkflowQueue<String>(Int.MAX_VALUE)

    override fun execute(iteration: ComputationIteration): ComputationIterationResult {
        val submissions = mutableListOf<String>()
        val assignmentTimeout = Duration.ofMinutes(iteration.computation.startToAssignTimeoutMinutes.toLong())
        val submissionTimeout = Duration.ofMinutes(iteration.computation.assignToSubmitTimeoutMinutes.toLong())
        val workflowInfo = Workflow.getInfo();
        while (submissions.size < iteration.population.cardinality.min) {
            val assignmentLimit = iteration.population.cardinality.max - submissions.size
            val assignments = collectAssignments(assignmentLimit, assignmentTimeout)
            val submissionLimit = iteration.population.cardinality.min - submissions.size
            if (assignments.size < submissionLimit) {
                val actual = submissions.size + assignments.size
                val msg = "Not enough agents available for assignment. Expected: $submissionLimit, actual: $actual"
                throw Workflow.wrap(RuntimeException(msg))
            }

            // todo: deduplicate: use HashMap with assignmentId as key?
            submissions += collectSubmissions(assignments, submissionLimit, submissionTimeout)
            // todo: impl continue-as-new in order to support big populations
        }

        // todo: aggregation of submissions
        // activity.aggregate([checkpoints]) -> target_checkpoint

        return computationIterationResult {
        }
    }

    override fun assignAgent(id: String) {
        assignmentQueue.put(id)
    }

    override fun submitAgent(id: String) {
        submissionQueue.put(id)
    }

    private fun collectAssignments(limit: Int, timeout: Duration): Set<String> {
        setAssignable(true)
        val assignments = mutableSetOf<String>()
        while (assignments.size < limit) {
            val assignment = assignmentQueue.poll(timeout) ?: return assignments
            assignments.add(assignment)
        }

        setAssignable(false)
        return assignments
    }

    private fun collectSubmissions(assignments: Set<String>, limit: Int, timeout: Duration): List<String> {
        val submissions = mutableListOf<String>()
        while (submissions.size < limit) {
            val submission = submissionQueue.poll(timeout) ?: return submissions
            // todo: get agent-session
            if (submission !in assignments) {
                // log.debug -- unexpected or expired agent tried to submit
                continue
            }

            submissions.add(submission)
        }

        return submissions
    }

    private fun setAssignable(value: Boolean) = Workflow.upsertTypedSearchAttributes(
        SearchAttributeUpdate.valueSet(assignableKey, value)
    )
}

/*
/fcp/v1/eligibilityevaltasks/{population_name}:request
    # get all available tasks for population with it's policies
    - [find] all running ComputationIterationWorkflow by population & assignable status
    - [query] policies
    - wf = start AgentAssignmentWorkflow([iterations], timers)
    - return wf.workflowId as sessionId

/fcp/v1/populations/{population_name}/taskassignments/{session_id}:performmultiple
    # request: subset of previously provided tasks
    - [find] by wf-id AgentAssignmentWorkflow
    - [signal] update tasks in wf: wf.updateTasks(request.tasks)

- no abort
 */


class AgentAssignmentWorkflowImpl : AgentAssignmentWorkflow {
    companion object {
        private val log = Workflow.getLogger(ComputationIterationWorkflowImpl::class.java)
    }

    private val performanceQueue = Workflow.newWorkflowQueue<AgentPerformance>(1)
    private val submissionQueue = Workflow.newWorkflowQueue<AgentSubmission>(1)

    override fun execute(assignment: AgentAssignment): AgentAssignmentResult {
        val performanceTimeout = Duration.ofMinutes(assignment.assignToPerformTimeoutMinutes.toLong())
        val assignmentId = Workflow.getInfo().workflowId
        val performance = performanceQueue.poll(performanceTimeout)
            ?: throw Workflow.wrap(
                RuntimeException("No performance received in time from assignment $assignmentId")
            )

        val eligible = assignment.iterationIdList.toSet()
        val selected = performance.iterationIdList.toSet()
        val effective = eligible intersect selected
        broadcastAssignment(effective, assignmentId)
        val submissionTimeout = Duration.ofMinutes(assignment.performToSubmitTimeoutMinutes.toLong())
        val submission = submissionQueue.poll(submissionTimeout)
            ?: throw Workflow.wrap(
                RuntimeException("No submission received in time from assignment $assignmentId")
            )

        // todo: agent waits all of its tasks to complete and than submit?
        broadcastSubmission(submission)
        return agentAssignmentResult {
            this.submission = submission
        }
    }

    override fun perform(performance: AgentPerformance) {   // todo: participate?
        performanceQueue.put(performance)
    }

    override fun submit(submission: AgentSubmission) {
        submissionQueue.put(submission)
    }

    private fun broadcastAssignment(iterationIds: Set<String>, assignmentId: String) {
        iterationIds.forEach { iterationId ->
            val iterationWorkflow = Workflow.newExternalWorkflowStub(
                ComputationIterationWorkflow::class.java,
                iterationId
            )

            try {
                iterationWorkflow.assignAgent(assignmentId) // todo: expand parameter
            } catch (e: Exception) {
                /// @note it's a normal case when the iteration is already completed because we always overassign
                log.debug("Failed to assign agent to iteration $iterationId", e)
            }
        }
    }

    private fun broadcastSubmission(submission: AgentSubmission) {
        submission.iterationSubmissionList.forEach { iterationSubmission ->
            val iterationWorkflow = Workflow.newExternalWorkflowStub(
                ComputationIterationWorkflow::class.java,
                iterationSubmission.iterationId
            )

            try {
                iterationWorkflow.submitAgent(iterationSubmission.checkpoint.path) // todo: correct
            } catch (e: Exception) {
                /// @note it's a normal case when the iteration is already completed because we always overassign
                log.debug("Failed to submit agent results to iteration ${iterationSubmission.iterationId}", e)
            }
        }
    }
}

/*class AgentAssignmentActivityImpl(private val workflowClient: WorkflowClient) : AgentAssignmentActivity {
    override fun broadcastAssign(query: ComputationIterationQuery): List<ComputationIterationStatus> {
        // Build search query
        val searchQuery = buildString {
            append("PopulationId='${query.populationId}'")
            if (query.status.isNotEmpty()) {
                append(" AND TaskStatus='${query.status}'")
            }
            append(" AND ExecutionStatus='Running'")
        }

        val results = mutableListOf<ComputationIterationStatus>()

        workflowClient.newSearchRequest()
            .setQuery(searchQuery)
            .setPageSize(100)
            .list()
            .forEach { execution ->
                results.add(computationIterationStatus {
                    workflowId = execution.execution.workflowId
                    runId = execution.execution.runId
                })
            }

        return results
    }
}*/