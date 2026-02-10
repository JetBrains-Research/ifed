package org.jetbrains.ifed.engine.server.sandbox.factory

import org.jetbrains.ifed.engine.server.api.*
import java.io.InputStream

class KotlinProxyServerEngine : ServerEngine {
  override suspend fun init(ctx: InitEngineContext) {
    throw UnsupportedOperationException("KotlinProxyServerEngine.init not implemented")
  }

  override suspend fun prepare(ctx: PrepareEngineContext) {
    throw UnsupportedOperationException("KotlinProxyServerEngine.prepare not implemented")
  }

  override suspend fun aggregate(ctx: AggregateEngineContext) {
    throw UnsupportedOperationException("KotlinProxyServerEngine.aggregate not implemented")
  }

  override suspend fun finalize(ctx: FinalizeEngineContext) {
    throw UnsupportedOperationException("KotlinProxyServerEngine.finalize not implemented")
  }

  override suspend fun createAgentPlan(planBytes: InputStream, iterationNumber: Long?): InputStream {
    throw UnsupportedOperationException("KotlinProxyServerEngine.createAgentPlan not implemented")
  }
}
