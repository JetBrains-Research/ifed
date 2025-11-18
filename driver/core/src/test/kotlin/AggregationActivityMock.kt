package org.jetbrains.ifed.driver.core

import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.executor.api.AggregationArgs
import org.jetbrains.ifed.executor.api.AggregationResult
import org.jetbrains.ifed.executor.api.ExecutionActivity
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

fun mockAggregationActivity() = mock<ExecutionActivity>().also { mock ->
  whenever(mock.aggregate(any())).thenAnswer { invocation ->
    val task = invocation.getArgument<AggregationArgs>(0)
    AggregationResult(targetCheckpoint = ArtifactReference(path = task.targetCheckpoint))
  }
}
