package org.jetbrains.ifed.driver.core

import org.jetbrains.ifed.aggregator.api.AggregationActivity
import org.jetbrains.ifed.aggregator.api.AggregationResult
import org.jetbrains.ifed.aggregator.api.AggregationTask
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

fun mockAggregationActivity() = mock<AggregationActivity>().also { mock ->
  whenever(mock.aggregate(any())).thenAnswer { invocation ->
    val task = invocation.getArgument<AggregationTask>(0)
    AggregationResult(targetCheckpoint = ArtifactReference(path = task.targetCheckpoint))
  }
}
