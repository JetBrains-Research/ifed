package org.jetbrains.ifed.engine.server.api

import org.jetbrains.ifed.engine.api.ExecutionEngineType

interface ServerEngineFactory {
  fun create(type: ExecutionEngineType): ServerEngine
}
