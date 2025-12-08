package org.jetbrains.ifed.engine.tff.server

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.flow.chunked
import kotlinx.coroutines.flow.consumeAsFlow
import kotlinx.io.bytestring.ByteString
import org.jetbrains.ifed.engine.api.FinalizeEngineContext
import org.jetbrains.ifed.engine.api.PrepareEngineContext
import org.jetbrains.ifed.engine.api.ServerEngine
import org.jetbrains.tff.engine.PlanParser
import org.slf4j.Logger
import org.slf4j.LoggerFactory

class TffServerEngine(private val batchSize: Int) : ServerEngine {
  companion object {
    val log: Logger = LoggerFactory.getLogger(TffServerEngine::class.java)
  }

  override suspend fun prepare(ctx: PrepareEngineContext) {
    log.info(
      "Starting prepare phase for TFF execution engine: {}",
      ctx.copy(plan = ByteString("<folder>".toByteArray()))
    )

    val parser = PlanParser(ctx.plan.toByteArray())
    val session = parser.createPrepareSession()
    session.run(
      ctx.serverCheckpointPath.toString(),
      ctx.outputAgentCheckpointPath.toString(),
      ctx.outputIntermediateCheckpointPath.toString()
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
      ctx.intermediateCheckpointPath.toString(),
      ctx.aggregatedCheckpointPath.toString(),
      ctx.outputServerCheckpointPath.toString()
    )
  }

  @OptIn(ExperimentalCoroutinesApi::class)
  override suspend fun aggregate(plan: ByteString, checkpoints: ReceiveChannel<ByteString>): ByteString {
    // todo: make multi-level aggregation like in ODP, if there will be a need
    log.info("Starting TFF aggregation with batch size: $batchSize")
    val parser = PlanParser(plan.toByteArray())
    val session = parser.createAggregationSession()
    var counter = 0
    checkpoints.consumeAsFlow().chunked(batchSize).collect { batch ->
      val checkpointBatch = batch.map { it.toByteArray() }.toTypedArray()
      session.accumulate(checkpointBatch)
      counter += batch.size
    }

    log.info("TFF checkpoint aggregation of $counter checkpoints completed")
    return ByteString(session.report())
  }

  override suspend fun createAgentPlan(plan: ByteString, iterationNumber: Long?): ByteString {
    log.info("Extracting client phase from plan")
    val parser = PlanParser(plan.toByteArray())
    return ByteString(parser.createClientPhase(iterationNumber ?: -1))
  }
}

// todo: in agent impl: DatasetRecord should be transformed into kotlin reflection and for tf.example
