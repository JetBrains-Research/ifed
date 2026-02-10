package org.jetbrains.ifed.engine.server.sandbox.factory

import org.jetbrains.ifed.engine.api.ExecutionEngineType
import org.jetbrains.ifed.engine.server.api.ServerEngineFactory

class SandboxServerEngineFactory : ServerEngineFactory {
  private val tffEngine = TffProxyServerEngine()
  private val kotlinEngine = KotlinProxyServerEngine()

  override fun create(type: ExecutionEngineType) = when (type) {
    ExecutionEngineType.TFF -> tffEngine
    ExecutionEngineType.KOTLIN -> kotlinEngine
    else -> throw IllegalArgumentException("Unknown execution engine type: $type")
  }
}
