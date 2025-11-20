package org.jetbrains.ifed.driver.core

import io.temporal.worker.Worker
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.driver.api.FederatedIteration
import org.jetbrains.ifed.driver.api.FederatedIterationResult
import org.jetbrains.ifed.driver.api.FederatedIterationWorkflow
import org.mockito.Mockito.mock
import org.mockito.kotlin.any
import org.mockito.kotlin.whenever

fun mockFederatedIterationWorkflow(worker: Worker): FederatedIterationWorkflow {
  val mock = mock<FederatedIterationWorkflow>()
  whenever(mock.execute(any())).thenAnswer { invocation ->
    val iteration = invocation.getArgument<FederatedIteration>(0)
    FederatedIterationResult(targetCheckpoint = ArtifactReference(path = iteration.computation.targetCheckpoint))
  }

  worker.registerWorkflowImplementationFactory(FederatedIterationWorkflow::class.java) { mock }
  return mock
}
