package org.jetbrains.ifed.sandbox.worker

import org.jetbrains.ifed.sandbox.AggregateRequest
import org.jetbrains.ifed.sandbox.AggregateResponse
import org.jetbrains.ifed.sandbox.CreateAgentPlanRequest
import org.jetbrains.ifed.sandbox.CreateAgentPlanResponse
import org.jetbrains.ifed.sandbox.FederateRequest
import org.jetbrains.ifed.sandbox.FederateResponse
import org.jetbrains.ifed.sandbox.FinalizeRequest
import org.jetbrains.ifed.sandbox.FinalizeResponse
import org.jetbrains.ifed.sandbox.InitRequest
import org.jetbrains.ifed.sandbox.InitResponse
import org.jetbrains.ifed.sandbox.PrepareRequest
import org.jetbrains.ifed.sandbox.PrepareResponse
import org.jetbrains.ifed.sandbox.SandboxEngineGrpcKt
import org.jetbrains.ifed.sandbox.ShutdownRequest
import org.jetbrains.ifed.sandbox.ShutdownResponse
import java.nio.file.Path

class SandboxServiceImpl(private val workDir: Path) : SandboxEngineGrpcKt.SandboxEngineCoroutineImplBase() {
  override suspend fun init(request: InitRequest) = InitResponse.getDefaultInstance()
  override suspend fun prepare(request: PrepareRequest) = PrepareResponse.getDefaultInstance()
  override suspend fun aggregate(request: AggregateRequest) = AggregateResponse.getDefaultInstance()
  override suspend fun finalize(request: FinalizeRequest) = FinalizeResponse.getDefaultInstance()
  override suspend fun createAgentPlan(request: CreateAgentPlanRequest) = CreateAgentPlanResponse.getDefaultInstance()
  override suspend fun federate(request: FederateRequest) = FederateResponse.getDefaultInstance()
  override suspend fun shutdown(request: ShutdownRequest) = ShutdownResponse.getDefaultInstance()
}
