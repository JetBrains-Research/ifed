package org.jetbrains.ifed.driver.core

import io.temporal.activity.ActivityOptions
import io.temporal.common.SearchAttributeUpdate
import io.temporal.workflow.Workflow
import org.jetbrains.ifed.aggregator.api.AggregationActivity
import org.jetbrains.ifed.aggregator.api.AggregationTask
import org.jetbrains.ifed.artifactStorage.api.ArtifactGroupReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.driver.api.*
import java.time.Duration

// todo: write tests...
class FederatedIterationWorkflowImpl : FederatedIterationWorkflow {
    companion object {
        private val log = Workflow.getLogger(FederatedIterationWorkflowImpl::class.java)
    }

    private val assignmentQueue = Workflow.newWorkflowQueue<AssignedAgent>(Int.MAX_VALUE)
    private val submissionQueue = Workflow.newWorkflowQueue<AgentIterationSubmission>(Int.MAX_VALUE)
    private lateinit var spec: FederatedIteration

    override fun execute(iteration: FederatedIteration): FederatedIterationResult {
        spec = iteration
        val submissions = mutableMapOf<String, AgentIterationSubmission>()
        while (submissions.size < iteration.population.cardinality.min) {
            val assignmentLimit = iteration.population.cardinality.max - submissions.size
            val assignments = collectAssignments(assignmentLimit, iteration.computation.startToAssignTimeout)
            val submissionLimit = iteration.population.cardinality.min - submissions.size
            if (assignments.size < submissionLimit) {
                val actual = submissions.size + assignments.size
                val msg = "Not enough agents available for assignment. Expected: $submissionLimit, actual: $actual"
                throw Workflow.wrap(RuntimeException(msg))
            }

            submissions += collectSubmissions(assignments, submissionLimit, iteration.computation.assignToSubmitTimeout)
            // todo: impl continue-as-new in order to support big populations
            // todo: make a state with signal queues, save/restore state
        }

        val aggregator = Workflow.newActivityStub(
            AggregationActivity::class.java,
            ActivityOptions.newBuilder()
                .setStartToCloseTimeout(iteration.computation.aggregateTimeout)
                .build()
        )

        val aggregationResult = aggregator.aggregate(
            AggregationTask(
                plan = iteration.computation.plan,
                sourceCheckpoints = ArtifactGroupReference(
                    dir = iteration.computation.workDir,
                    refs = submissions.map { it.value.checkpoint }
                ),
                targetCheckpoint = iteration.computation.targetCheckpoint,
                engine = iteration.computation.engine,
                storage = iteration.storage,
            )
        )

        return FederatedIterationResult(
            targetCheckpoint = aggregationResult.targetCheckpoint,
        )
    }

    override fun assignAgent(agent: AssignedAgent) {
        assignmentQueue.put(agent)
    }

    override fun submitAgent(submission: AgentIterationSubmission) {
        submissionQueue.put(submission)
    }

    override fun getAssignment(agent: AssignedAgent) = IterationAssignment(
        // todo: generate signed url
        storage = spec.storage,
        baseDir = spec.computation.workDir,
        plan = spec.computation.plan,
        targetCheckpoint = ArtifactReference(path = "a/${agent.agentId}/checkpoint"),
        sourceCheckpoint = spec.computation.sourceCheckpoint,
        engine = spec.computation.engine,
    )

    private fun collectAssignments(limit: Int, timeout: Duration): Set<String> {
        setAssignable(true)
        val assignments = mutableSetOf<String>()
        while (assignments.size < limit) {
            val assignment = assignmentQueue.poll(timeout) ?: return assignments
            assignments.add(assignment.agentId)
        }

        setAssignable(false)
        return assignments
    }

    private fun collectSubmissions(
        assignments: Set<String>,
        limit: Int,
        timeout: Duration
    ): Map<String, AgentIterationSubmission> {
        val submissions = mutableMapOf<String, AgentIterationSubmission>()
        while (submissions.size < limit) {
            val submission = submissionQueue.poll(timeout) ?: return submissions
            if (submission.agentId !in assignments) {
                log.debug("Unexpected or expired agent tried to submit")
                continue
            }

            submissions[submission.agentId] = submission
        }

        return submissions
    }

    private fun setAssignable(value: Boolean) = Workflow.upsertTypedSearchAttributes(
        SearchAttributeUpdate.valueSet(SearchAttrs.ITERATION_ASSIGNABLE, value)
    )
}