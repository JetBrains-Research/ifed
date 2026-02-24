package org.jetbrains.ifed.engine.factory.inproc.server

import org.jetbrains.ifed.engine.api.common.ExecutionEngineType
import org.jetbrains.ifed.engine.api.server.ServerEngine
import org.jetbrains.ifed.engine.api.server.ServerEngineFactory
import org.jetbrains.ifed.engine.kotlin.server.KotlinServerEngine
import org.jetbrains.ifed.engine.tff.server.TffServerEngine

data class InprocServerEngineConfig(
  val batchSize: Int = 1,
)

class InprocServerEngineFactory(ctx: InprocServerEngineConfig) : ServerEngineFactory {
  private val tffEngine = TffServerEngine(ctx.batchSize)
  private val kotlinEngine = KotlinServerEngine()

  override fun create(type: ExecutionEngineType): ServerEngine = when (type) {
    ExecutionEngineType.TFF -> tffEngine
    ExecutionEngineType.KOTLIN -> kotlinEngine
    else -> throw IllegalArgumentException("Unknown execution engine type: $type")
  }

  override suspend fun start() {}
  override fun close() {}
}
