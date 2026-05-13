package org.jetbrains.ifed.engine.sandbox.server.proxy

import org.jetbrains.ifed.engine.api.common.ExecutionEngineType
import org.jetbrains.ifed.engine.api.server.*
import org.jetbrains.ifed.engine.sandbox.pool.CommandExecutor
import org.jetbrains.ifed.engine.sandbox.pool.WorkerPool
import org.jetbrains.ifed.sandbox.CommandType
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipFile

class ServerEngineProxy(
  private val engineType: ExecutionEngineType,
  workers: WorkerPool,
  private val envFactory: TaskEnvironmentFactory = NoopTaskEnvironmentFactory,
) : ServerEngine {
  private val executor = CommandExecutor(workers, engineType)

  override suspend fun init(ctx: InitEngineContext) {
    val env = createEnv(ctx.planPath)
    try {
      executor.run(CommandType.CT_INIT, env) {
        InitEngineContext(
          planPath = it.source(ctx.planPath),
          serverStatePath = it.target(ctx.serverStatePath),
          agentPlanPath = it.source(ctx.agentPlanPath),
        )
      }
    } finally {
      env.close()
    }
  }

  override suspend fun prepare(ctx: PrepareEngineContext) {
    val env = createEnv(ctx.planPath)
    try {
      executor.run(CommandType.CT_PREPARE, env) {
        PrepareEngineContext(
          planPath = it.source(ctx.planPath),
          serverStatePath = it.source(ctx.serverStatePath),
          agentStatePath = it.target(ctx.agentStatePath),
          interStatePath = it.target(ctx.interStatePath),
        )
      }
    } finally {
      env.close()
    }
  }

  override suspend fun aggregate(ctx: AggregateEngineContext) {
    val env = createEnv(ctx.planPath)
    try {
      executor.run(CommandType.CT_AGGREGATE, env) {
        AggregateEngineContext(
          planPath = it.source(ctx.planPath),
          agentStatePaths = ctx.agentStatePaths.map { path -> it.source(path) },
          aggrStatePath = it.target(ctx.aggrStatePath),
        )
      }
    } finally {
      env.close()
    }
  }

  override suspend fun finalize(ctx: FinalizeEngineContext) {
    val env = createEnv(ctx.planPath)
    try {
      executor.run(CommandType.CT_FINALIZE, env) {
        FinalizeEngineContext(
          planPath = it.source(ctx.planPath),
          aggrStatePath = it.source(ctx.aggrStatePath),
          interStatePath = it.source(ctx.interStatePath),
          serverStatePath = it.target(ctx.serverStatePath),
        )
      }
    } finally {
      env.close()
    }
  }

  private fun createEnv(planPath: String): TaskEnvironment {
    val envDir = extractEnvDir(Path.of(planPath))
    return envFactory.create(engineType, envDir)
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
    } catch (_: Exception) {
      // Not a zip or no env/ directory -- return empty dir
    }
    return tmpDir
  }
}
