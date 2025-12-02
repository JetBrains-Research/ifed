package org.jetbrains.ifed.assigner.core

import io.temporal.workflow.Workflow
import org.jetbrains.ifed.assigner.api.http.*
import org.jetbrains.ifed.assigner.api.temporal.AgentSessionWorkflow
import org.jetbrains.ifed.common.temporal.nonRetryable
import org.jetbrains.ifed.driver.api.temporal.FederatedIterationWorkflow

class AgentSessionWorkflowImpl : AgentSessionWorkflow {
  companion object {
    private val log = Workflow.getLogger(AgentSessionWorkflowImpl::class.java)
  }

  private val assignmentQueue = Workflow.newWorkflowQueue<AgentAssignment>(1)
  private val submissionQueue = Workflow.newWorkflowQueue<TaskSubmission>(Int.MAX_VALUE)
  private val taskIndex: MutableMap<String, AgentTask> = mutableMapOf()

  override fun execute(context: AgentSessionContext): AgentSessionResult {
    val agentId = Workflow.getInfo().workflowId
    context.eligibleTasks.forEach { task -> taskIndex[task.taskId] = task }

    val assignment = assignmentQueue.cancellablePoll(context.startToAssignTimeout)
      ?: throw nonRetryable(RuntimeException("No assignment received in time from agent $agentId"))

    val eligible = context.eligibleTasks.map { it.iterationId }.toSet()
    val assigned = assignment.taskIds.toSet().mapNotNull { taskIndex[it]?.iterationId }.toSet()
    val effective = eligible intersect assigned
    if (effective.isEmpty()) {
      throw nonRetryable(RuntimeException("No task assigned to agent $agentId"))
    }

    val submissions = mutableListOf<TaskSubmission>()
    val submitted = mutableSetOf<String>()
    while (submissions.size < effective.size) {
      val submission = submissionQueue.cancellablePoll(context.assignToSubmitTimeout)
        ?: throw nonRetryable(RuntimeException("No submission received in time from agent $agentId"))

      val task = taskIndex[submission.taskId]
      if (task == null) {
        log.debug("Submission for task ${submission.taskId} from agent $agentId ignored: not found")
        continue
      }

      if (task.iterationId in submitted) {
        log.debug("Submission for task ${submission.taskId} from agent $agentId ignored: duplicate")
        continue
      }

      if (task.iterationId in effective) {
        submitToIteration(task, agentId)
        submissions.add(submission)
        submitted.add(task.iterationId)
      } else {
        log.debug("Submission for task ${submission.taskId} from agent $agentId ignored: not assigned")
      }
    }

    return AgentSessionResult(submissions = submissions)
  }

  override fun assign(assignment: AgentAssignment) {
    assignmentQueue.put(assignment)
  }

  override fun submit(submission: TaskSubmission) {
    submissionQueue.put(submission)
  }

  override fun getTasks(selector: AgentSessionTaskSelector): AgentTasks {
    return AgentTasks(tasks = selector.taskIds.toSet().mapNotNull { taskIndex[it] })
  }

  private fun submitToIteration(task: AgentTask, agentId: String) {
    val iterWorkflow = Workflow.newExternalWorkflowStub(FederatedIterationWorkflow::class.java, task.iterationId)
    try {
      // @note: for conformance with the new protocol
      iterWorkflow.propose(
        AgentProposal(
          agentId = agentId,
          sizeMb = 100,
          iterationId = task.iterationId,
          checksum = ""
        )
      )
      iterWorkflow.submit(AgentSubmission(agentId = agentId, iterationId = task.iterationId, checksum = ""))
    } catch (e: Exception) {
      /// @note it's a normal case when the iteration is already completed because we always over-assign agents
      log.debug("Failed to submit agent $agentId results to task ${task.taskId} (${task.iterationId})", e)
    }
  }
}
