package org.jetbrains.ifed.agent.core

import org.jetbrains.ifed.engine.api.ExecutionEngineType
import org.jetbrains.ifed.engine.kotlin.KotlinAgentEngine

class AgentEngineFactory() {
  //private val jsonEngine = JsonServerEngine()
  //private val tffEngine = TffServerEngine(ctx.batchSize)
  private val kotlinEngine = KotlinAgentEngine()

  fun create(type: ExecutionEngineType) = when (type) {
    ExecutionEngineType.KOTLIN -> kotlinEngine
    else -> throw IllegalArgumentException("Unknown execution engine type: $type")
  }
}
