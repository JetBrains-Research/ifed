package org.jetbrains.ifed.engine.server.sandbox.factory

import org.jetbrains.ifed.engine.server.api.*
import java.io.InputStream

class TffProxyServerEngine : ServerEngine {
  override suspend fun init(ctx: InitEngineContext) {
    throw UnsupportedOperationException("TffProxyServerEngine.init not implemented")
  }

  override suspend fun prepare(ctx: PrepareEngineContext) {
    throw UnsupportedOperationException("TffProxyServerEngine.prepare not implemented")
  }

  override suspend fun aggregate(ctx: AggregateEngineContext) {
    throw UnsupportedOperationException("TffProxyServerEngine.aggregate not implemented")
  }

  override suspend fun finalize(ctx: FinalizeEngineContext) {
    throw UnsupportedOperationException("TffProxyServerEngine.finalize not implemented")
  }

  override suspend fun createAgentPlan(planBytes: InputStream, iterationNumber: Long?): InputStream {
    throw UnsupportedOperationException("TffProxyServerEngine.createAgentPlan not implemented")
  }
}
