package org.jetbrains.ifed.assigner.core

import io.temporal.failure.ApplicationFailure
import io.temporal.workflow.Workflow
import org.jetbrains.ifed.assigner.api.*
import org.jetbrains.ifed.driver.api.AgentIterationSubmission
import org.jetbrains.ifed.driver.api.AssignedAgent
import org.jetbrains.ifed.driver.api.FederatedIterationWorkflow

class AgentSessionWorkflowImpl : AgentSessionWorkflow {
    companion object {
        private val log = Workflow.getLogger(AgentSessionWorkflowImpl::class.java)
    }

    private val assignmentQueue = Workflow.newWorkflowQueue<AgentAssignment>(1)
    private val submissionQueue = Workflow.newWorkflowQueue<IterationSubmission>(Int.MAX_VALUE)
    private val taskIndex: MutableMap<String, AgentTask> = mutableMapOf()

    override fun execute(context: AgentSessionContext): AgentSessionResult {
        val agentId = Workflow.getInfo().workflowId
        context.eligibleTasks.forEach { task -> taskIndex[task.taskId] = task }

        val assignment = assignmentQueue.poll(context.startToAssignTimeout)
            ?: throw nonRetryable(
                RuntimeException("No assignment received in time from agent $agentId")
            )

        val eligible = context.eligibleTasks.map { it.iterationId }.toSet()
        val assigned = assignment.taskIds.toSet().mapNotNull { taskIndex[it]?.iterationId }.toSet()
        val effective = eligible intersect assigned
        if (effective.isEmpty()) {
            throw nonRetryable(
                RuntimeException("No iterations assigned to agent $agentId")
            )
        }

        broadcastAssignment(effective, agentId)
        val submissions = mutableListOf<IterationSubmission>()
        val submitted = mutableSetOf<String>()
        while (submissions.size < effective.size) {
            val submission = submissionQueue.poll(context.assignToSubmitTimeout)
                ?: throw nonRetryable(
                    RuntimeException("No submission received in time from agent $agentId")
                )

            if (submission.iterationId in submitted) {
                log.debug("Ignoring duplicate submission for iteration ${submission.iterationId}")
                continue
            }

            if (submission.iterationId in effective) {
                sendSubmission(submission, agentId)
                submissions.add(submission)
                submitted.add(submission.iterationId)
            } else {
                log.debug(
                    "Ignoring submission for iteration ${submission.iterationId} because " +
                            "it's not assigned to agent $agentId"
                )
            }
        }

        return AgentSessionResult(submissions = submissions)
    }

    override fun assign(assignment: AgentAssignment) {
        assignmentQueue.put(assignment)
    }

    override fun submit(submission: IterationSubmission) {
        submissionQueue.put(submission)
    }

    override fun getTasks(selector: AgentSessionTaskSelector): AgentTasks {
        return AgentTasks(tasks = selector.taskIds.toSet().mapNotNull { taskIndex[it] })
    }

    private fun nonRetryable(e: Exception) = ApplicationFailure.newNonRetryableFailure(
        e.message, e::class.java.name
    )

    private fun broadcastAssignment(iterationIds: Set<String>, agentId: String) {
        iterationIds.forEach { iterationId ->
            val iterationWorkflow = Workflow.newExternalWorkflowStub(
                FederatedIterationWorkflow::class.java,
                iterationId
            )

            try {
                iterationWorkflow.assignAgent(AssignedAgent(agentId))
            } catch (e: Exception) {
                /// @note it's a normal case when the iteration is already completed because
                // we always over-assign agents
                log.debug("Failed to assign agent $agentId to iteration $iterationId", e)
            }
        }
    }

    private fun sendSubmission(submission: IterationSubmission, agentId: String) {
        val iterationWorkflow = Workflow.newExternalWorkflowStub(
            FederatedIterationWorkflow::class.java,
            submission.iterationId
        )

        try {
            iterationWorkflow.submitAgent(
                AgentIterationSubmission(
                    agentId = agentId,
                    submission.checkpoint
                )
            )
        } catch (e: Exception) {
            /// @note it's a normal case when the iteration is already completed because
            // we always over-assign agents
            log.debug("Failed to submit agent $agentId results to iteration ${submission.iterationId}", e)
        }
    }
}