package org.jetbrains.ifed.driver.core

import io.mockk.every
import io.mockk.mockk
import io.temporal.worker.Worker
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.driver.api.http.FederatedIteration
import org.jetbrains.ifed.driver.api.http.FederatedIterationResult
import org.jetbrains.ifed.driver.api.temporal.FederatedIterationWorkflow

fun mockFederatedIterationWorkflow(worker: Worker): FederatedIterationWorkflow {
  val mock = mockk<FederatedIterationWorkflow>()
  every { mock.execute(any()) } answers {
    val iteration = firstArg<FederatedIteration>()
    FederatedIterationResult(ArtifactReference(iteration.computation.targetCheckpoint, "some"))
  }

  worker.registerWorkflowImplementationFactory(FederatedIterationWorkflow::class.java) { mock }
  return mock
}
