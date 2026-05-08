package org.jetbrains.ifed.engine.pytorch.server

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import org.jetbrains.ifed.engine.api.server.*
import org.jetbrains.ifed.engine.pytorch.common.PytorchServerPlanBundle
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path

/** PyTorch server engine: each phase passes state paths directly to runner.py
 * (which writes torch.jit.save zip-archives and reads both that and the agent's
 * single-blob format). */
class PytorchServerEngine(venvPath: Path) : ServerEngine {
  companion object {
    private val log = LoggerFactory.getLogger(PytorchServerEngine::class.java)
    private val mapper = jacksonObjectMapper()
  }

  private val bridge = PytorchServerBridge(venvPath)

  override suspend fun init(ctx: InitEngineContext) {
    PytorchServerPlanBundle.load(Path.of(ctx.planPath)).use { plan ->
      ensureParent(ctx.serverStatePath)
      runPhase("init", plan, mapOf("server_state_path" to ctx.serverStatePath))
    }
  }

  override suspend fun prepare(ctx: PrepareEngineContext) {
    PytorchServerPlanBundle.load(Path.of(ctx.planPath)).use { plan ->
      ensureParent(ctx.agentStatePath)
      ensureParent(ctx.interStatePath)
      runPhase("prepare", plan, mapOf(
        "server_state_path" to ctx.serverStatePath,
        "agent_state_path" to ctx.agentStatePath,
        "inter_state_path" to ctx.interStatePath,
      ))
    }
  }

  override suspend fun aggregate(ctx: AggregateEngineContext) {
    PytorchServerPlanBundle.load(Path.of(ctx.planPath)).use { plan ->
      ensureParent(ctx.aggrStatePath)
      runPhase("aggregate", plan, mapOf(
        "agent_state_paths" to ctx.agentStatePaths,
        "aggr_state_path" to ctx.aggrStatePath,
      ))
    }
  }

  override suspend fun finalize(ctx: FinalizeEngineContext) {
    PytorchServerPlanBundle.load(Path.of(ctx.planPath)).use { plan ->
      ensureParent(ctx.serverStatePath)
      runPhase("finalize", plan, mapOf(
        "aggr_state_path" to ctx.aggrStatePath,
        "inter_state_path" to ctx.interStatePath,
        "server_state_path" to ctx.serverStatePath,
      ))
    }
  }

  private fun ensureParent(path: String) {
    Path.of(path).parent?.let { Files.createDirectories(it) }
  }

  private suspend fun runPhase(phase: String, plan: PytorchServerPlanBundle, context: Map<String, Any>) {
    val contextJson = mapper.writeValueAsString(context)
    log.info("Running pytorch phase={}", phase)
    bridge.runPhase(phase, plan.serverPyPath.toString(), contextJson)
  }
}
