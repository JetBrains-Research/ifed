package org.jetbrains.ifed.engine.server.sandbox.factory

import WorkerCommand
import WorkerPool
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.protobuf.ProtoBuf
import kotlinx.serialization.serializer
import org.jetbrains.ifed.engine.api.ExecutionEngineType
import org.jetbrains.ifed.engine.server.api.*
import org.jetbrains.ifed.sandbox.CommandType
import org.jetbrains.ifed.sandbox.ExecuteRequest
import java.nio.file.Files
import java.nio.file.Path
import com.google.protobuf.ByteString as ProtoByteString

// todo: share with agent
interface ContextTransformer {
  fun inn(src: String): String
  fun out(src: String): String
}

class CommandExecutor(val engineType: ExecutionEngineType, val workers: WorkerPool) {
  suspend inline fun <reified T> run(
    commandType: CommandType,
    crossinline block: (ContextTransformer) -> T
  ) {
    val command = object : WorkerCommand {
      private val mapping: MutableMap<Path, Path> = mutableMapOf()

      @OptIn(ExperimentalSerializationApi::class)
      private inline fun <reified T> build(context: T): ExecuteRequest {
        val serializer = serializer<T>()
        val bytes = ProtoBuf.encodeToByteArray(serializer, context)
        return ExecuteRequest.newBuilder()
          .setEngineType(engineType.name)
          .setCommandType(commandType)
          .setPayload(ProtoByteString.copyFrom(bytes))
          .build()
      }

      override fun makeRequest(inputDir: Path, outputDir: Path): ExecuteRequest {
        val tx = object : ContextTransformer {
          override fun inn(src: String): String {
            val srcPath = Path.of(src)
            val dstPath = inputDir.resolve(srcPath.fileName)
            return Files.createLink(dstPath, srcPath).toString()
          }

          override fun out(src: String): String {
            val srcPath = Path.of(src)
            val dstPath = outputDir.resolve(srcPath.fileName)
            mapping[dstPath] = srcPath
            return dstPath.toString()
          }
        }

        return build(block(tx))
      }

      override fun done() = mapping
        .filter { (dstPath, _) -> Files.exists(dstPath) }
        .forEach { (dstPath, srcPath) -> Files.createLink(srcPath, dstPath) }
    }

    workers.post(command)
  }
}

class ServerEngineProxy(engineType: ExecutionEngineType, workers: WorkerPool) : ServerEngine {
  private val executor = CommandExecutor(engineType, workers)

  override suspend fun init(ctx: InitEngineContext) = executor.run(CommandType.CT_INIT) {
    InitEngineContext(
      planPath = it.inn(ctx.planPath),
      serverStatePath = it.out(ctx.serverStatePath)
    )
  }

  override suspend fun prepare(ctx: PrepareEngineContext) = executor.run(CommandType.CT_PREPARE) {
    PrepareEngineContext(
      planPath = it.inn(ctx.planPath),
      serverStatePath = it.inn(ctx.serverStatePath),
      agentStatePath = it.out(ctx.agentStatePath),
      interStatePath = it.out(ctx.interStatePath)
    )
  }

  override suspend fun aggregate(ctx: AggregateEngineContext) = executor.run(CommandType.CT_AGGREGATE) {
    AggregateEngineContext(
      planPath = it.inn(ctx.planPath),
      agentStatePaths = ctx.agentStatePaths.map { path -> it.inn(path) },
      aggrStatePath = it.out(ctx.aggrStatePath)
    )
  }

  override suspend fun finalize(ctx: FinalizeEngineContext) = executor.run(CommandType.CT_FINALIZE) {
    FinalizeEngineContext(
      planPath = it.inn(ctx.planPath),
      serverStatePath = it.inn(ctx.serverStatePath),
      aggrStatePath = it.out(ctx.aggrStatePath),
      interStatePath = it.out(ctx.interStatePath),
    )
  }

  override suspend fun createAgentPlan(ctx: CreateAgentPlanContext) = executor.run(CommandType.CT_AGENT_PLAN) {
    CreateAgentPlanContext(
      planPath = it.inn(ctx.planPath),
      agentPlanPath = it.out(ctx.agentPlanPath),
      iterationNumber = ctx.iterationNumber
    )
  }
}
