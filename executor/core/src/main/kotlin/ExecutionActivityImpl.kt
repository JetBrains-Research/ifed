package org.jetbrains.ifed.executor.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.jetbrains.ifed.artifactStorage.factory.createArtifactStorage
import org.jetbrains.ifed.common.std.map
import org.jetbrains.ifed.common.temporal.nonRetryable
import org.jetbrains.ifed.executor.api.*
import org.slf4j.Logger
import org.slf4j.LoggerFactory

class ExecutionActivityImpl(private val ctx: ExecutionEngineContext) : ExecutionActivity {
  companion object {
    val log: Logger = LoggerFactory.getLogger(ExecutionActivityImpl::class.java)
  }

  private val engines = ExecutionEngineFactory(ctx)

  // todo: create prepare & result activities

  override fun aggregate(args: AggregationArgs): AggregationResult = runBlocking(Dispatchers.IO) {
    log.debug("Executing aggregation with args: {}", args)
    val storage = createArtifactStorage(args.storage, ctx.artifactStorageMirror)
    val engine = engines.create(args.engine.type)
    try {
      log.debug("Reading checkpoints and plan from storage")
      val plan = storage.read(args.plan)
      log.debug("Reading checkpoints from storage")
      val checkpoints = storage.read(args.sourceCheckpoints).map { it.content }
      log.debug("Executing aggregation")
      val aggregatedBytes = engine.aggregate(plan, checkpoints)
      log.debug("Writing aggregation result to storage")
      val result = AggregationResult(
        targetCheckpoint = storage.write(args.targetCheckpoint, aggregatedBytes)
      )

      log.debug("Aggregation completed successfully: {}", result)
      result
    } catch (e: Exception) {
      log.error("Aggregation failed", e)
      throw nonRetryable(e)
    }
  }

  override fun createClientPlan(args: ClientPlanArgs): ClientPlanResult = runBlocking(Dispatchers.IO) {
    log.debug("Executing client plan with args: {}", args)
    val storage = createArtifactStorage(args.storage, ctx.artifactStorageMirror)
    val engine = engines.create(args.engine.type)
    try {
      log.debug("Reading plan and client plan from storage")
      val plan = storage.read(args.plan)
      log.debug("Building client plan")
      val clientPlan = engine.createClientPlan(plan, args.iterationNumber)
      log.debug("Writing client plan to storage")
      val result = ClientPlanResult(
        clientPlan = storage.write(args.clientPlan, clientPlan)
      )

      log.debug("Client plan completed successfully: {}", result)
      result
    } catch (e: Exception) {
      log.error("Client plan failed", e)
      throw nonRetryable(e)
    }
  }
}
