package org.jetbrains.ifed.driver.core

import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.executor.api.*
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

fun mockExecutionActivity() = mock<ExecutionActivity>().also { mock ->
  whenever(mock.aggregate(any())).thenAnswer { invocation ->
    val task = invocation.getArgument<AggregationArgs>(0)
    AggregationResult(ArtifactReference(task.targetCheckpoint, "some"))
  }
  whenever(mock.extractAgentPlan(any())).thenAnswer { invocation ->
    val path = invocation.getArgument<AgentPlanArgs>(0).clientPlan
    AgentPlanResult(ArtifactReference(path, "some"))
  }

  whenever(mock.prepare(any())).thenAnswer { invocation ->
    PreparationResult(
      ArtifactReference(invocation.getArgument<PreparationArgs>(0).agentCheckpoint, ""),
      ArtifactReference(invocation.getArgument<PreparationArgs>(0).interCheckpoint, "")
    )
  }

  whenever(mock.finalize(any())).thenAnswer { invocation ->
    FinalizationResult(ArtifactReference(invocation.getArgument<FinalizationArgs>(0).serverCheckpoint, ""))
  }
}
