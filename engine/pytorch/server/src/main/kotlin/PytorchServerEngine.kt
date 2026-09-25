package org.jetbrains.ifed.engine.pytorch.server

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import org.jetbrains.ifed.common.std.deleteRecursivelyNoFollow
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
    throw IllegalStateException(
      "The server does not compute initial state. init() is evaluated when the " +
        "plan is compiled and submitted as the task's sourceState. Submit the task " +
        "with a sourceState, or add init() to the plan and recompile."
    )
  }

  override suspend fun prepare(ctx: PrepareEngineContext) {
    PytorchServerPlanBundle.load(Path.of(ctx.planPath)).use { plan ->
      ensureParent(ctx.agentStatePath)
      ensureParent(ctx.interStatePath)
      runPhase("prepare", plan, buildMap {
        put("server_state_path", ctx.serverStatePath)
        put("agent_state_path", ctx.agentStatePath)
        put("inter_state_path", ctx.interStatePath)
        ctx.metricsSinkPath?.let { put("metrics_sink_path", it) }
      })
    }
  }

  override suspend fun aggregate(ctx: AggregateEngineContext) {
    PytorchServerPlanBundle.load(Path.of(ctx.planPath)).use { plan ->
      ensureParent(ctx.aggrStatePath)
      val checkedDir = Files.createTempDirectory(Path.of(ctx.aggrStatePath).toAbsolutePath().parent, "agent-states-")
      try {
        val states = ctx.agentStatePaths.mapIndexed { index, path ->
          val target = checkedDir.resolve("$index.state")
          prepareAgentState(Path.of(path), target)
          target.toString()
        }
        runPhase("aggregate", plan, buildMap {
          put("agent_state_paths", states)
          put("aggr_state_path", ctx.aggrStatePath)
          ctx.metricsSinkPath?.let { put("metrics_sink_path", it) }
        })
      } finally {
        deleteRecursivelyNoFollow(checkedDir)
      }
    }
  }

  override suspend fun finalize(ctx: FinalizeEngineContext) {
    PytorchServerPlanBundle.load(Path.of(ctx.planPath)).use { plan ->
      ensureParent(ctx.serverStatePath)
      runPhase("finalize", plan, buildMap {
        put("aggr_state_path", ctx.aggrStatePath)
        put("inter_state_path", ctx.interStatePath)
        put("server_state_path", ctx.serverStatePath)
        ctx.metricsSinkPath?.let { put("metrics_sink_path", it) }
      })
    }
  }

  private fun ensureParent(path: String) {
    Path.of(path).parent?.let { Files.createDirectories(it) }
  }

  private suspend fun runPhase(phase: String, plan: PytorchServerPlanBundle, context: Map<String, Any>) {
    val contextJson = mapper.writeValueAsString(context)
    log.info("Running pytorch phase={}", phase)
    bridge.runPhase(phase, plan.serverDir.toString(), contextJson)
  }
}
