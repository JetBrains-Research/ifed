package org.jetbrains.ifed.driver.core

import io.mockk.every
import io.mockk.mockk
import io.temporal.worker.Worker
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.executor.api.*

fun mockExecutionActivity(): ExecutionActivity {
  val mock = mockk<ExecutionActivity>()

  every { mock.aggregate(any()) } answers {
    val task = firstArg<AggregationArgs>()
    AggregationResult(ArtifactReference(task.aggrState, "some"))
  }

  every { mock.extractAgentPlan(any()) } answers {
    val path = firstArg<AgentPlanArgs>().clientPlan
    AgentPlanResult(ArtifactReference(path, "some"))
  }

  every { mock.prepare(any()) } answers {
    PreparationResult(
      ArtifactReference(firstArg<PreparationArgs>().agentState, ""),
      ArtifactReference(firstArg<PreparationArgs>().interState, "")
    )
  }

  every { mock.finalize(any()) } answers {
    FinalizationResult(ArtifactReference(firstArg<FinalizationArgs>().serverState, ""))
  }

  every { mock.init(any()) } answers {
    val args = firstArg<InitArgs>()
    InitResult(ArtifactReference(args.serverState, "some"))
  }

  return mock
}

fun mockExecutionActivity(worker: Worker): ExecutionActivity {
  val mock = mockExecutionActivity()
  worker.registerActivitiesImplementations(mock)
  return mock
}
