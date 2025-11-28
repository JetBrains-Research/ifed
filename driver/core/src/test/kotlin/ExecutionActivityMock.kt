package org.jetbrains.ifed.driver.core

import io.mockk.every
import io.mockk.mockk
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.executor.api.*

fun mockExecutionActivity() = mockk<ExecutionActivity>().also { mock ->
  every { mock.aggregate(any()) } answers {
    val task = firstArg<AggregationArgs>()
    AggregationResult(ArtifactReference(task.targetCheckpoint, "some"))
  }
  every { mock.extractAgentPlan(any()) } answers {
    val path = firstArg<AgentPlanArgs>().clientPlan
    AgentPlanResult(ArtifactReference(path, "some"))
  }

  every { mock.prepare(any()) } answers {
    PreparationResult(
      ArtifactReference(firstArg<PreparationArgs>().agentCheckpoint, ""),
      ArtifactReference(firstArg<PreparationArgs>().interCheckpoint, "")
    )
  }

  every { mock.finalize(any()) } answers {
    FinalizationResult(ArtifactReference(firstArg<FinalizationArgs>().serverCheckpoint, ""))
  }
}
