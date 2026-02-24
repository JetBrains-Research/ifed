package org.jetbrains.ifed.engine.api.server

import org.jetbrains.ifed.engine.api.common.ExecutionEngineType

interface ServerEngineFactory : AutoCloseable {
  suspend fun start()
  fun create(type: ExecutionEngineType): ServerEngine
}
