package org.jetbrains.ifed.driver.core

import io.mockk.every
import io.mockk.mockk
import io.temporal.worker.Worker
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.assigner.api.http.AgentAbort
import org.jetbrains.ifed.assigner.api.http.AgentProposal
import org.jetbrains.ifed.assigner.api.http.AgentProposalUpload
import org.jetbrains.ifed.assigner.api.http.AgentSubmission
import org.jetbrains.ifed.assigner.api.http.AgentTask
import org.jetbrains.ifed.assigner.api.http.IterationErrorStats
import org.jetbrains.ifed.driver.api.http.FederatedIterationResult
import org.jetbrains.ifed.driver.api.temporal.FederatedIterationWorkflow
import org.jetbrains.ifed.driver.api.temporal.WorkflowIteration

fun mockFederatedIterationWorkflow(worker: Worker): FederatedIterationWorkflow {
  val mock = mockk<FederatedIterationWorkflow>()
  every { mock.execute(any()) } answers {
    val iteration = firstArg<WorkflowIteration>()
    FederatedIterationResult(ArtifactReference(iteration.targetState, "some"))
  }

  worker.registerWorkflowImplementationFactory(FederatedIterationWorkflow::class.java) { mock }
  return mock
}

// Registers a plain anonymous-object factory; `execute` delegates to the given lambda.
// Plain objects are used (not mockk answers{}) to avoid holding mockk's recorder lock across Workflow.sleep.
fun registerIteration(worker: Worker, execute: (WorkflowIteration) -> FederatedIterationResult) {
  worker.registerWorkflowImplementationFactory(FederatedIterationWorkflow::class.java) {
    object : FederatedIterationWorkflow {
      override fun execute(iteration: WorkflowIteration): FederatedIterationResult = execute(iteration)
      override fun propose(proposal: AgentProposal) {}
      override fun submit(submission: AgentSubmission) {}
      override fun abort(abort: AgentAbort) {}
      override fun agentTask(): AgentTask = error("not used")
      override fun getApproval(agentId: String): AgentProposalUpload = error("not used")
      override fun getAbortStats(): IterationErrorStats = error("not used")
    }
  }
}
