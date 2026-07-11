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
    private const val MAX_MODEL_PT_SIZE = 100L * 1024 * 1024 * 1024  // 100 GiB ceiling against zip-bomb
  }

  private val bridge = PytorchServerBridge(venvPath)

  override suspend fun init(ctx: InitEngineContext) {
    PytorchServerPlanBundle.load(Path.of(ctx.planPath)).use { plan ->
      ensureParent(ctx.serverStatePath)
      withTmpDir { tmp ->
        val modelPt = extractModelPt(Path.of(ctx.agentPlanPath), tmp)
        runPhase("init", plan, mapOf(
          "server_state_path" to ctx.serverStatePath,
          "model_pt_path" to modelPt.toString(),
        ))
      }
    }
  }

  private fun extractModelPt(agentPlanZip: Path, targetDir: Path): Path {
    val target = targetDir.resolve("model.pt")
    java.util.zip.ZipFile(agentPlanZip.toFile()).use { zip ->
      val entry = zip.getEntry("model.pt")
        ?: error("model.pt not found in agent plan bundle: $agentPlanZip")
      zip.getInputStream(entry).use { input ->
        target.toFile().outputStream().use { output ->
          val buf = ByteArray(64 * 1024)
          var written = 0L
          while (true) {
            val n = input.read(buf)
            if (n < 0) break
            written += n
            if (written > MAX_MODEL_PT_SIZE) {
              error("model.pt extraction exceeded $MAX_MODEL_PT_SIZE bytes (zip-bomb defense)")
            }
            output.write(buf, 0, n)
          }
        }
      }
    }
    return target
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
      runPhase("aggregate", plan, buildMap {
        put("agent_state_paths", ctx.agentStatePaths)
        put("aggr_state_path", ctx.aggrStatePath)
        ctx.metricsSinkPath?.let { put("metrics_sink_path", it) }
      })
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

  private inline fun withTmpDir(block: (Path) -> Unit) {
    val tmp = Files.createTempDirectory("pytorch_init").toRealPath()
    try {
      block(tmp)
    } finally {
      deleteRecursivelyNoFollow(tmp)
    }
  }

  private suspend fun runPhase(phase: String, plan: PytorchServerPlanBundle, context: Map<String, Any>) {
    val contextJson = mapper.writeValueAsString(context)
    log.info("Running pytorch phase={}", phase)
    bridge.runPhase(phase, plan.serverDir.toString(), contextJson)
  }
}
