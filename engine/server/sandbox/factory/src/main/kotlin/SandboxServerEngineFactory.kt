package org.jetbrains.ifed.engine.server.sandbox.factory

import org.jetbrains.ifed.engine.api.ExecutionEngineType
import org.jetbrains.ifed.engine.server.api.ServerEngine
import org.jetbrains.ifed.engine.server.api.ServerEngineFactory

class SandboxServerEngineFactory : ServerEngineFactory {
  private val tffEngine = ServerEngineProxy(ExecutionEngineType.TFF)
  private val kotlinEngine = ServerEngineProxy(ExecutionEngineType.KOTLIN)

  override fun create(type: ExecutionEngineType): ServerEngine = when (type) {
    ExecutionEngineType.TFF -> tffEngine
    ExecutionEngineType.KOTLIN -> kotlinEngine
    else -> throw IllegalArgumentException("Unknown execution engine type: $type")
  }
}
