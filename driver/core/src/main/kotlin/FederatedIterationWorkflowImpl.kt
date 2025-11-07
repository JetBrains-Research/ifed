package org.jetbrains.ifed.driver.core

import io.temporal.activity.ActivityOptions
import io.temporal.common.SearchAttributeUpdate
import io.temporal.failure.ApplicationFailure
import io.temporal.workflow.Workflow
import org.jetbrains.ifed.aggregator.api.AggregationActivity
import org.jetbrains.ifed.aggregator.api.AggregationTask
import org.jetbrains.ifed.artifactStorage.api.ArtifactGroupReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.driver.api.*
import java.time.Duration

class FederatedIterationWorkflowImpl : FederatedIterationWorkflow {
    companion object {
        private val log = Workflow.getLogger(FederatedIterationWorkflowImpl::class.java)
    }

    private val assignmentQueue = Workflow.newWorkflowQueue<AssignedAgent>(Int.MAX_VALUE)
    private val submissionQueue = Workflow.newWorkflowQueue<AgentSubmission>(Int.MAX_VALUE)
    private lateinit var iteration: FederatedIteration

    override fun execute(iteration: FederatedIteration): FederatedIterationResult {
        log.debug("Executing federated iteration workflow: {}", iteration)
        this.iteration = validate(iteration)
        setupSearchAttributes(iteration)
        val submissions = mutableMapOf<String, AgentSubmission>()
        while (submissions.size < iteration.population.cardinality.min) {
            val assignmentLimit = iteration.population.cardinality.max - submissions.size
            val assignments = collectAssignments(assignmentLimit, iteration.computation.startToAssignTimeout)
            val submissionLimit = iteration.population.cardinality.min - submissions.size
            if (assignments.size < submissionLimit) {
                val actual = submissions.size + assignments.size
                val expected = iteration.population.cardinality.min
                val msg = "Not enough agents available for assignment. Expected: $expected, actual: $actual"
                throw nonRetryable(RuntimeException(msg))
            }

            submissions += collectSubmissions(assignments, submissionLimit, iteration.computation.assignToSubmitTimeout)
            log.debug("Submissions collected in total: ${submissions.size}")
            // todo: impl continue-as-new in order to support big populations
            // todo: make a state with signal queues, save/restore state
        }

        val aggregator = Workflow.newActivityStub(
            AggregationActivity::class.java,
            ActivityOptions.newBuilder()
                .setStartToCloseTimeout(iteration.computation.aggregateTimeout)
                .build()
        )

        log.debug("Starting aggregation")
        val aggregationResult = aggregator.aggregate(
            AggregationTask(
                federatedTaskId = iteration.taskId,
                federatedIterationNumber = iteration.iterationNumber,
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

        log.debug("Aggregation finished")
        return FederatedIterationResult(
            targetCheckpoint = aggregationResult.targetCheckpoint,
        )
    }

    override fun assignAgent(agent: AssignedAgent) {
        assignmentQueue.put(agent)
    }

    override fun submitAgent(submission: AgentSubmission) {
        submissionQueue.put(submission)
    }

    override fun getAssignment(agent: AssignedAgent) = IterationAssignment(
        // todo: maybe replace with describe? and move logic to agent session side?
        // todo: generate signed url
        storage = iteration.storage,
        plan = iteration.computation.plan,
        targetCheckpoint = ArtifactReference(
            path = "${iteration.computation.workDir}/${agent.agentId}/checkpoint"
        ),
        sourceCheckpoint = iteration.computation.sourceCheckpoint,
        engine = iteration.computation.engine,
    )

    override fun describe() = iteration

    private fun validate(iteration: FederatedIteration) = iteration.population.cardinality.let {
        try {
            require(it.min > 0) { "Population cardinality must be greater than 0" }
            require(it.max >= it.min) { "Population cardinality range must be valid" }
        } catch (e: Exception) {
            throw nonRetryable(e)
        }

        iteration
    }

    private fun nonRetryable(e: Exception) = ApplicationFailure.newNonRetryableFailure(
        e.message, e::class.java.name
    )

    private fun collectAssignments(limit: Int, timeout: Duration): Set<String> {
        setAssignable(true)
        val assignments = mutableSetOf<String>()
        while (assignments.size < limit) {
            val assignment = assignmentQueue.poll(timeout)
            if (assignment == null) {
                log.warn("Not all assignments received in time: $timeout. Expected: $limit, actual: ${assignments.size}")
                break
            }

            assignments.add(assignment.agentId)
        }

        log.debug("Assignments collected on step: ${assignments.size}")
        setAssignable(false)
        return assignments
    }

    private fun collectSubmissions(
        assignments: Set<String>,
        limit: Int,
        timeout: Duration
    ): Map<String, AgentSubmission> {
        val submissions = mutableMapOf<String, AgentSubmission>()
        while (submissions.size < limit) {
            val submission = submissionQueue.poll(timeout)
            if (submission == null) {
                log.warn("Not all submissions received in time: $timeout. Expected: $limit, actual: ${submissions.size}")
                break
            }

            if (submission.agentId !in assignments) {
                log.debug("Unexpected or expired agent tried to submit")
                continue
            }

            submissions[submission.agentId] = submission
        }

        return submissions
    }

    private fun setAssignable(value: Boolean) {
        val assignable = SearchAttributeUpdate.valueSet(SearchAttrs.ASSIGNABLE, value)
        Workflow.upsertTypedSearchAttributes(assignable)
        log.debug("Set ${SearchAttrs.ASSIGNABLE.name} to '$value'")
    }

    private fun setupSearchAttributes(iteration: FederatedIteration) {
        val population = SearchAttributeUpdate.valueSet(SearchAttrs.POPULATION, iteration.population.name)
        Workflow.upsertTypedSearchAttributes(population)
        log.debug("Search attributes have been set up")
    }
}