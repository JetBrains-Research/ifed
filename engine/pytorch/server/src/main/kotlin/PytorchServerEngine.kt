package org.jetbrains.ifed.engine.pytorch.server

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import org.jetbrains.ifed.engine.api.server.*
import org.jetbrains.ifed.engine.pytorch.common.PytorchServerPlanBundle
import org.jetbrains.ifed.engine.pytorch.common.StateZip
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path

class PytorchServerEngine(venvPath: Path) : ServerEngine {
  companion object {
    private val log = LoggerFactory.getLogger(PytorchServerEngine::class.java)
    private val mapper = jacksonObjectMapper()
  }

  private val bridge = PytorchServerBridge(venvPath)

  override suspend fun init(ctx: InitEngineContext) {
    PytorchServerPlanBundle.load(Path.of(ctx.planPath)).use { plan ->
      withTmpDir { tmp ->
        val stateDir = "$tmp/server_state"
        runPhase("init", plan, mapOf("server_state_path" to stateDir))
        StateZip.zipState(stateDir, ctx.serverStatePath)
      }
    }
  }

  override suspend fun prepare(ctx: PrepareEngineContext) {
    PytorchServerPlanBundle.load(Path.of(ctx.planPath)).use { plan ->
      withTmpDir { tmp ->
        val serverStateDir = StateZip.unzipStateTo(ctx.serverStatePath, "$tmp/server_state")
        val agentStateDir = "$tmp/agent_state"
        val interStateDir = "$tmp/inter_state"
        runPhase("prepare", plan, mapOf(
          "server_state_path" to serverStateDir,
          "agent_state_path" to agentStateDir,
          "inter_state_path" to interStateDir,
        ))
        StateZip.zipState(agentStateDir, ctx.agentStatePath)
        StateZip.zipState(interStateDir, ctx.interStatePath)
      }
    }
  }

  override suspend fun aggregate(ctx: AggregateEngineContext) {
    PytorchServerPlanBundle.load(Path.of(ctx.planPath)).use { plan ->
      withTmpDir { tmp ->
        val agentStateDirs = ctx.agentStatePaths.mapIndexed { i, path ->
          StateZip.unzipStateTo(path, "$tmp/agent_state_$i")
        }
        val aggrStateDir = "$tmp/aggr_state"
        runPhase("aggregate", plan, mapOf(
          "agent_state_paths" to agentStateDirs,
          "aggr_state_path" to aggrStateDir,
        ))
        StateZip.zipState(aggrStateDir, ctx.aggrStatePath)
      }
    }
  }

  override suspend fun finalize(ctx: FinalizeEngineContext) {
    PytorchServerPlanBundle.load(Path.of(ctx.planPath)).use { plan ->
      withTmpDir { tmp ->
        val aggrStateDir = StateZip.unzipStateTo(ctx.aggrStatePath, "$tmp/aggr_state")
        val interStateDir = StateZip.unzipStateTo(ctx.interStatePath, "$tmp/inter_state")
        val serverStateDir = "$tmp/server_state"
        runPhase("finalize", plan, mapOf(
          "aggr_state_path" to aggrStateDir,
          "inter_state_path" to interStateDir,
          "server_state_path" to serverStateDir,
        ))
        StateZip.zipState(serverStateDir, ctx.serverStatePath)
      }
    }
  }

  private inline fun withTmpDir(block: (String) -> Unit) {
    val tmp = Files.createTempDirectory("pytorch_phase").toRealPath().toString()
    try {
      block(tmp)
    } finally {
      Path.of(tmp).toFile().deleteRecursively()
    }
  }

  private suspend fun runPhase(phase: String, plan: PytorchServerPlanBundle, context: Map<String, Any>) {
    val contextJson = mapper.writeValueAsString(context)
    log.info("Running pytorch phase={}", phase)
    bridge.runPhase(phase, plan.serverPyPath.toString(), contextJson)
  }
}
