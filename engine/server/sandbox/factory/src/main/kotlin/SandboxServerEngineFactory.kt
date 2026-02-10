package org.jetbrains.ifed.engine.server.sandbox.factory

import org.jetbrains.ifed.engine.api.ExecutionEngineType
import org.jetbrains.ifed.engine.server.api.ServerEngine
import org.jetbrains.ifed.engine.server.api.ServerEngineFactory
import java.io.Closeable
import java.nio.file.Path

// task queue -- channel
// dynamic pool size -- no task for some period, worker must die, have task -- spawn worker process
class SandboxServerEngineFactory(socketPath: Path) : ServerEngineFactory, Closeable {
  private val channel = createUnixDomainSocketChannel(socketPath)
  private val tffEngine = ServerEngineProxy(ExecutionEngineType.TFF, channel)
  private val kotlinEngine = ServerEngineProxy(ExecutionEngineType.KOTLIN, channel)

  override fun create(type: ExecutionEngineType): ServerEngine = when (type) {
    ExecutionEngineType.TFF -> tffEngine
    ExecutionEngineType.KOTLIN -> kotlinEngine
    else -> throw IllegalArgumentException("Unknown execution engine type: $type")
  }

  override fun close() {
    tffEngine.close()
    kotlinEngine.close()
  }
}
