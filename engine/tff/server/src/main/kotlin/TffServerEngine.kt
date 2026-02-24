package org.jetbrains.ifed.engine.tff.server

import kotlin.io.path.Path
import org.jetbrains.ifed.engine.api.server.*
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
    log.info("Starting prepare phase for TFF execution engine")

    val planBytes = Path(ctx.planPath).toFile().readBytes()
    val parser = PlanParser(planBytes)
    val session = parser.createPrepareSession()
    session.run(
      ctx.serverStatePath,
      ctx.agentStatePath,
      ctx.interStatePath
    )
  }

  override suspend fun finalize(ctx: FinalizeEngineContext) {
    log.info("Starting finalize phase for TFF execution engine")
    val planBytes = Path(ctx.planPath).toFile().readBytes()
    val parser = PlanParser(planBytes)
    val session = parser.createResultSession()
    session.run(
      ctx.interStatePath,
      ctx.aggrStatePath,
      ctx.serverStatePath
    )
  }

  override suspend fun aggregate(ctx: AggregateEngineContext) {
    // todo: make multi-level aggregation like in ODP, if there will be a need
    log.info("Starting TFF aggregation with batch size: $batchSize, agent states count: ${ctx.agentStatePaths.size}")
    val planBytes = Path(ctx.planPath).toFile().readBytes()
    val parser = PlanParser(planBytes)
    val session = parser.createAggregationSession()

    // Process agent states in batches - pass file paths as strings
    ctx.agentStatePaths.chunked(batchSize).forEach { batch ->
      session.accumulate(batch.toTypedArray())
    }

    log.info("TFF state aggregation of ${ctx.agentStatePaths.size} states completed")
    session.report(ctx.aggrStatePath)
  }

  override suspend fun createAgentPlan(ctx: CreateAgentPlanContext) {
    log.info("Extracting client phase from plan")
    val planBytes = Path(ctx.planPath).toFile().readBytes()
    val parser = PlanParser(planBytes)
    val clientPhaseBytes = parser.createClientPhase(ctx.iterationNumber ?: -1)
    Path(ctx.agentPlanPath).toFile().writeBytes(clientPhaseBytes)
  }
}

// todo: in agent impl: DatasetRecord should be transformed into kotlin reflection and for tf.example
