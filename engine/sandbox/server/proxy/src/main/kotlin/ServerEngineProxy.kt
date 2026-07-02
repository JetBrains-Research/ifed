package org.jetbrains.ifed.engine.sandbox.server.proxy

import org.jetbrains.ifed.common.std.deleteRecursivelyNoFollow
import org.jetbrains.ifed.engine.api.common.ExecutionEngineType
import org.jetbrains.ifed.engine.api.server.AggregateEngineContext
import org.jetbrains.ifed.engine.api.server.FinalizeEngineContext
import org.jetbrains.ifed.engine.api.server.InitEngineContext
import org.jetbrains.ifed.engine.api.server.PrepareEngineContext
import org.jetbrains.ifed.engine.api.server.ServerEngine
import org.jetbrains.ifed.engine.api.server.TaskEnvironment
import org.jetbrains.ifed.engine.api.server.TaskEnvironmentFactory
import org.jetbrains.ifed.engine.sandbox.pool.CommandExecutor
import org.jetbrains.ifed.engine.sandbox.pool.WorkerPool
import org.jetbrains.ifed.sandbox.CommandType
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipFile

class ServerEngineProxy(
  private val engineType: ExecutionEngineType,
  workers: WorkerPool,
  private val envFactory: TaskEnvironmentFactory,
) : ServerEngine {
  companion object {
    private val log = LoggerFactory.getLogger(ServerEngineProxy::class.java)
  }
  private val executor = CommandExecutor(workers, engineType)

  override suspend fun init(ctx: InitEngineContext) = withEnv(ctx.planPath) { env ->
    executor.run(CommandType.CT_INIT, env, ctx.taskId) {
      InitEngineContext(
        planPath = it.source(ctx.planPath),
        serverStatePath = it.target(ctx.serverStatePath),
        agentPlanPath = it.source(ctx.agentPlanPath),
        taskId = ctx.taskId,
      )
    }
  }

  override suspend fun prepare(ctx: PrepareEngineContext) = withEnv(ctx.planPath) { env ->
    executor.run(CommandType.CT_PREPARE, env, ctx.taskId) {
      PrepareEngineContext(
        planPath = it.source(ctx.planPath),
        serverStatePath = it.source(ctx.serverStatePath),
        agentStatePath = it.target(ctx.agentStatePath),
        interStatePath = it.target(ctx.interStatePath),
        taskId = ctx.taskId,
        metricsSinkPath = ctx.metricsSinkPath?.let { path -> it.target(path) },
      )
    }
  }

  override suspend fun aggregate(ctx: AggregateEngineContext) = withEnv(ctx.planPath) { env ->
    executor.run(CommandType.CT_AGGREGATE, env, ctx.taskId) {
      AggregateEngineContext(
        planPath = it.source(ctx.planPath),
        agentStatePaths = ctx.agentStatePaths.map { path -> it.source(path) },
        aggrStatePath = it.target(ctx.aggrStatePath),
        taskId = ctx.taskId,
        metricsSinkPath = ctx.metricsSinkPath?.let { path -> it.target(path) },
      )
    }
  }

  override suspend fun finalize(ctx: FinalizeEngineContext) = withEnv(ctx.planPath) { env ->
    executor.run(CommandType.CT_FINALIZE, env, ctx.taskId) {
      FinalizeEngineContext(
        planPath = it.source(ctx.planPath),
        aggrStatePath = it.source(ctx.aggrStatePath),
        interStatePath = it.source(ctx.interStatePath),
        serverStatePath = it.target(ctx.serverStatePath),
        taskId = ctx.taskId,
        metricsSinkPath = ctx.metricsSinkPath?.let { path -> it.target(path) },
      )
    }
  }

  private inline fun withEnv(planPath: String, block: (env: TaskEnvironment) -> Unit) {
    val tmpDir = extractEnvDir(Path.of(planPath))
    try {
      val env = envFactory.create(engineType, tmpDir.resolve("env"))
      block(env)
    } finally {
      deleteRecursivelyNoFollow(tmpDir)
    }
  }

  private fun extractEnvDir(planPath: Path): Path {
    val tmpDir = Files.createTempDirectory("ifed-env-")
    if (!Files.exists(planPath)) return tmpDir
    try {
      ZipFile(planPath.toFile()).use { zip ->
        for (entry in zip.entries()) {
          if (entry.name.startsWith("env/") && !entry.isDirectory) {
            val target = tmpDir.resolve(entry.name)
            Files.createDirectories(target.parent)
            zip.getInputStream(entry).use { Files.copy(it, target) }
          }
        }
      }
    } catch (e: Exception) {
      log.warn("Failed to extract env/ from plan: {}", e.message)
    }
    return tmpDir
  }
}
