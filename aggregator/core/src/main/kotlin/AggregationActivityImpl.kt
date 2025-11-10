package org.jetbrains.ifed.aggregator.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.jetbrains.ifed.aggregator.api.AggregationActivity
import org.jetbrains.ifed.aggregator.api.AggregationResult
import org.jetbrains.ifed.aggregator.api.AggregationTask
import org.jetbrains.ifed.artifactStorage.factory.createArtifactStorage
import org.jetbrains.ifed.common.std.map
import org.jetbrains.ifed.common.temporal.nonRetryable

class AggregationActivityImpl(ctx: AggregationEngineContext) : AggregationActivity {
    private val engines = AggregationEngineFactory(ctx)

    override fun aggregate(task: AggregationTask): AggregationResult = runBlocking(Dispatchers.IO) {
        val storage = createArtifactStorage(task.storage)
        val engine = engines.create(task.engine.type)
        try {
            val plan = storage.read(task.plan)
            val checkpoints = storage.read(task.sourceCheckpoints).map { it.content }
            val aggregatedBytes = engine.aggregate(plan, checkpoints)
            AggregationResult(
                targetCheckpoint = storage.write(task.targetCheckpoint.path, aggregatedBytes)
            )
        } catch (e: Exception) {
            throw nonRetryable(e)
        }
    }
}