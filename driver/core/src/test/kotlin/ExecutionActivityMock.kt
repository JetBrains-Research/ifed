package org.jetbrains.ifed.driver.core

import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.executor.api.*
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

fun mockExecutionActivity() = mock<ExecutionActivity>().also { mock ->
  whenever(mock.aggregate(any())).thenAnswer { invocation ->
    val task = invocation.getArgument<AggregationArgs>(0)
    AggregationResult(checkpoint = ArtifactReference(path = task.targetCheckpoint))
  }
  whenever(mock.extractAgentPlan(any())).thenAnswer { invocation ->
    val path = invocation.getArgument<AgentPlanArgs>(0).clientPlan
    AgentPlanResult(
      plan = ArtifactReference(path = path, checksum = "some")
    )
  }
}
