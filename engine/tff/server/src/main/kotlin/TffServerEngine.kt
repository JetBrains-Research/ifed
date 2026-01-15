package org.jetbrains.ifed.engine.tff.server

import kotlinx.io.bytestring.ByteString
import org.jetbrains.ifed.engine.api.AggregateEngineContext
import org.jetbrains.ifed.engine.api.FinalizeEngineContext
import org.jetbrains.ifed.engine.api.InitEngineContext
import org.jetbrains.ifed.engine.api.PrepareEngineContext
import org.jetbrains.ifed.engine.api.ServerEngine
import org.jetbrains.tff.engine.PlanParser
import org.slf4j.Logger
import org.slf4j.LoggerFactory

class TffServerEngine(private val batchSize: Int) : ServerEngine {
  companion object {
    val log: Logger = LoggerFactory.getLogger(TffServerEngine::class.java)
  }

  override suspend fun init(ctx: InitEngineContext) {
    // @note: to support it, we need to pass init_fn code as well as a next_fn now
    throw UnsupportedOperationException("TFF engine does not support initialization from code")
  }

  override suspend fun prepare(ctx: PrepareEngineContext) {
    log.info(
      "Starting prepare phase for TFF execution engine: {}",
      ctx.copy(plan = ByteString("<folder>".toByteArray()))
    )

    val parser = PlanParser(ctx.plan.toByteArray())
    val session = parser.createPrepareSession()
    session.run(
      ctx.serverStatePath.toString(),
      ctx.agentStatePath.toString(),
      ctx.interStatePath.toString()
    )
  }

  override suspend fun finalize(ctx: FinalizeEngineContext) {
    log.info(
      "Starting finalize phase for TFF execution engine: {}",
      ctx.copy(plan = ByteString("<folder>".toByteArray()))
    )
    val parser = PlanParser(ctx.plan.toByteArray())
    val session = parser.createResultSession()
    session.run(
      ctx.interStatePath.toString(),
      ctx.aggrStatePath.toString(),
      ctx.serverStatePath.toString()
    )
  }

  override suspend fun aggregate(ctx: AggregateEngineContext) {
    // todo: make multi-level aggregation like in ODP, if there will be a need
    log.info(
      "Starting TFF aggregation with batch size: $batchSize, agent states count: {}",
      ctx.agentStatePaths.size
    )
    val parser = PlanParser(ctx.plan.toByteArray())
    val session = parser.createAggregationSession()

    // Process agent states in batches - pass file paths as strings
    ctx.agentStatePaths.chunked(batchSize).forEach { batch ->
      val pathBatch = batch.map { it.toString() }.toTypedArray()
      session.accumulate(pathBatch)
    }

    log.info("TFF state aggregation of ${ctx.agentStatePaths.size} states completed")
    session.report(ctx.aggrStatePath.toString())
  }

  override suspend fun createAgentPlan(planBytes: ByteString, iterationNumber: Long?): ByteString {
    log.info("Extracting client phase from plan")
    val parser = PlanParser(planBytes.toByteArray())
    return ByteString(parser.createClientPhase(iterationNumber ?: -1))
  }
}

// todo: in agent impl: DatasetRecord should be transformed into kotlin reflection and for tf.example
