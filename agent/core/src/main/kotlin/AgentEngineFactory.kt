package org.jetbrains.ifed.agent.core

import org.jetbrains.ifed.engine.api.common.ExecutionEngineType
import org.jetbrains.ifed.engine.agent.kotlin.KotlinAgentEngine

class AgentEngineFactory {
  private val kotlinEngine = KotlinAgentEngine()

  fun create(type: ExecutionEngineType) = when (type) {
    ExecutionEngineType.KOTLIN -> kotlinEngine
    else -> throw IllegalArgumentException("Unknown execution engine type: $type")
  }
}
