package org.jetbrains.ifed.engine.server.api

import org.jetbrains.ifed.engine.api.ExecutionEngineType

interface ServerEngineFactory : AutoCloseable {
  suspend fun start()
  fun create(type: ExecutionEngineType): ServerEngine
}
