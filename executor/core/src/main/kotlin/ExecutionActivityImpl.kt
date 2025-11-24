package org.jetbrains.ifed.executor.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.io.bytestring.ByteString
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorage
import org.jetbrains.ifed.artifactStorage.factory.createArtifactStorage
import org.jetbrains.ifed.common.std.map
import org.jetbrains.ifed.common.temporal.nonRetryable
import org.jetbrains.ifed.engine.api.FinalizeEngineContext
import org.jetbrains.ifed.engine.api.PrepareEngineContext
import org.jetbrains.ifed.executor.api.*
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.io.File
import java.nio.file.Path

class ExecutionActivityImpl(private val ctx: ExecutionEngineContext) : ExecutionActivity {
  companion object {
    val log: Logger = LoggerFactory.getLogger(ExecutionActivityImpl::class.java)
  }

  private val engines = ExecutionEngineFactory(ctx)

  override fun prepare(args: PreparationArgs): PreparationResult = runBlocking(Dispatchers.IO) {
    log.debug("Executing prepare phase with args: {}", args)
    val storage = createArtifactStorage(args.storage, ctx.artifactStorageMirror)
    val engine = engines.create(args.engine.type)
    val tmpDir = ctx.tmpDir.resolve("${args.taskId}/prepare").toFile().apply {
      if (exists()) {
        deleteRecursively()
        mkdirs()
      }
    }

    try {
      val plan = storage.read(args.plan)
      val serverCkpt = copyToFile(storage, args.serverCheckpoint, tmpDir.resolve("server.ckpt"))
      val agentCkpt = tmpDir.resolve("agent.ckpt").toPath()
      val interCkpt = tmpDir.resolve("inter.ckpt").toPath()
      engine.prepare(
        PrepareEngineContext(
          plan = plan,
          serverCheckpointPath = serverCkpt,
          outputAgentCheckpointPath = agentCkpt,
          outputIntermediateCheckpointPath = interCkpt,
        )
      )

      return@runBlocking PreparationResult(
        interCheckpoint = copyToStorage(storage, interCkpt, args.interCheckpoint),
        agentCheckpoint = copyToStorage(storage, agentCkpt, args.agentCheckpoint)
      )
    } catch (e: Exception) {
      log.error("Prepare failed", e)
      throw nonRetryable(e)
    } finally {
      tmpDir.deleteRecursively()
    }
  }

  override fun finalize(args: FinalizationArgs): FinalizationResult = runBlocking(Dispatchers.IO) {
    log.debug("Executing finalize phase with args: {}", args)
    val storage = createArtifactStorage(args.storage, ctx.artifactStorageMirror)
    val engine = engines.create(args.engine.type)
    val tmpDir = createTmpDir("${args.taskId}/finalize")

    try {
      // todo: make local caching
      val plan = storage.read(args.plan)
      val serverCkpt = tmpDir.resolve("server.ckpt").toPath()
      engine.finalize(
        FinalizeEngineContext(
          plan = plan,
          aggregatedCheckpointPath = copyToFile(storage, args.aggregatedCheckpoint, tmpDir.resolve("aggr.ckpt")),
          intermediateCheckpointPath = copyToFile(storage, args.interCheckpoint, tmpDir.resolve("inter.ckpt")),
          outputServerCheckpointPath = serverCkpt,
        )
      )

      return@runBlocking FinalizationResult(
        checkpoint = copyToStorage(storage, serverCkpt, args.serverCheckpoint),
      )
    } catch (e: Exception) {
      log.error("Prepare failed", e)
      throw nonRetryable(e)
    } finally {
      tmpDir.deleteRecursively()
    }
  }

  override fun aggregate(args: AggregationArgs): AggregationResult = runBlocking(Dispatchers.IO) {
    log.debug("Executing aggregation with args: {}", args)
    val storage = createArtifactStorage(args.storage, ctx.artifactStorageMirror)
    val engine = engines.create(args.engine.type)
    try {
      log.debug("Reading plan from storage: {}", args.plan)
      val plan = storage.read(args.plan)
      log.debug("Reading checkpoints from storage: {}", args.sourceCheckpoints)
      val checkpoints = storage.read(args.sourceCheckpoints).map { it.content }
      log.debug("Executing aggregation")
      val aggregatedBytes = engine.aggregate(plan, checkpoints)
      log.debug("Writing aggregation result to storage")
      AggregationResult(checkpoint = storage.write(args.targetCheckpoint, aggregatedBytes)).also {
        log.debug("Aggregation completed successfully: {}", it)
      }
    } catch (e: Exception) {
      log.error("Aggregation failed", e)
      throw nonRetryable(e)
    }
  }

  override fun extractAgentPlan(args: AgentPlanArgs): AgentPlanResult = runBlocking(Dispatchers.IO) {
    log.debug("Executing client plan with args: {}", args)
    val storage = createArtifactStorage(args.storage, ctx.artifactStorageMirror)
    val engine = engines.create(args.engine.type)
    try {
      log.debug("Reading plan from storage : {}", args.plan)
      val plan = storage.read(args.plan)
      log.debug("Building client plan")
      val clientPlan = engine.createAgentPlan(plan, args.iterationNumber)
      log.debug("Writing client plan to storage")
      val result = AgentPlanResult(
        plan = storage.write(args.clientPlan, clientPlan)
      )

      log.debug("Client plan completed successfully: {}", result)
      result
    } catch (e: Exception) {
      log.error("Client plan failed", e)
      throw nonRetryable(e)
    }
  }

  private fun createTmpDir(prefix: String) = ctx.tmpDir.resolve(prefix).toFile().apply {
    if (exists()) {
      deleteRecursively()
      mkdirs()
    }
  }

  private suspend fun copyToFile(storage: ArtifactStorage, source: ArtifactReference, target: File): Path {
    val content = storage.read(source)
    log.debug("Writing {} to local file {}", source, target.path)
    if (target.exists()) {
      target.delete()
    }

    withContext(Dispatchers.IO) {
      target.parentFile.mkdirs()
      target.createNewFile()
    }

    target.writeBytes(content.toByteArray())
    return target.toPath()
  }

  private suspend fun copyToStorage(storage: ArtifactStorage, source: Path, target: String): ArtifactReference {
    val srcFile = source.toFile()
    val content = if (srcFile.exists()) srcFile.readBytes() else ByteArray(0)
    return storage.write(target, ByteString(content))
  }
}
