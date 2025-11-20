package org.jetbrains.ifed.executor.engine.tff

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.flow.chunked
import kotlinx.coroutines.flow.consumeAsFlow
import kotlinx.io.bytestring.ByteString
import org.jetbrains.ifed.engine.api.ExecutionEngine
import org.jetbrains.tff.engine.PlanParser
import org.slf4j.Logger
import org.slf4j.LoggerFactory

class TffExecutionEngine(private val batchSize: Int) : ExecutionEngine {
  companion object {
    val log: Logger = LoggerFactory.getLogger(TffExecutionEngine::class.java)
  }

  @OptIn(ExperimentalCoroutinesApi::class)
  override suspend fun aggregate(plan: ByteString, checkpoints: ReceiveChannel<ByteString>): ByteString {
    log.info("Starting TFF aggregation with batch size: $batchSize")
    val parser = PlanParser(plan.toByteArray())
    val session = parser.createAggregationSession()
    var counter = 0
    checkpoints.consumeAsFlow().chunked(batchSize).collect { batch ->
      val checkpointBatch = batch.map { it.toByteArray() }.toTypedArray()
      session.accumulate(checkpointBatch)
      //session.mergeWith(checkpointBatch)
      counter += batch.size
    }

    log.info("TFF checkpoint aggregation of $counter checkpoints completed")
    return ByteString(session.report())
  }

  override suspend fun createClientPlan(plan: ByteString, iterationNumber: Long?): ByteString {
    log.info("Extracting client phase from plan")
    val parser = PlanParser(plan.toByteArray())
    return ByteString(parser.createClientPhase(iterationNumber ?: -1))
  }
}
