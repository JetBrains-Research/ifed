package org.jetbrains.ifed.executor.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.jetbrains.ifed.artifactStorage.factory.createArtifactStorage
import org.jetbrains.ifed.common.std.map
import org.jetbrains.ifed.common.temporal.nonRetryable
import org.jetbrains.ifed.engine.api.FinalizeEngineContext
import org.jetbrains.ifed.engine.api.InitEngineContext
import org.jetbrains.ifed.engine.api.PrepareEngineContext
import org.jetbrains.ifed.executor.api.*
import org.slf4j.Logger
import org.slf4j.LoggerFactory

class ExecutionActivityImpl(private val ctx: ServerEngineContext) : ExecutionActivity {
  companion object {
    val log: Logger = LoggerFactory.getLogger(ExecutionActivityImpl::class.java)
  }

  private val engines = ServerEngineFactory(ctx)

  override fun init(args: InitArgs) = runBlocking(Dispatchers.IO) {
    log.debug("Executing init phase with args: {}", args)
    val tmpDir = createTmpDir("${args.taskId}/init").toPath()
    try {
      val storage = createArtifactStorage(args.storage, ctx.artifactStorageMirror)
      val engine = engines.create(args.engine.type)
      val initState = tmpDir.resolve("init.ckpt")
      engine.init(
        InitEngineContext(
          plan = storage.read(args.plan),
          serverStatePath = initState,
        )
      )

      val serverState = storage.upload(initState, args.serverState)
      InitResult(serverState)
    } catch (e: Exception) {
      log.error("Init failed", e)
      throw nonRetryable(e)
    } finally {
      tmpDir.toFile().deleteRecursively()
    }
  }

  override fun prepare(args: PreparationArgs): PreparationResult = runBlocking(Dispatchers.IO) {
    log.debug("Executing prepare phase with args: {}", args)
    val tmpDir = createTmpDir("${args.taskId}/prepared").toPath()
    try {
      val storage = createArtifactStorage(args.storage, ctx.artifactStorageMirror)
      val engine = engines.create(args.engine.type)
      val plan = storage.read(args.plan)
      val serverCkpt = storage.download(args.serverState, tmpDir.resolve("server.ckpt"))
      val agentCkpt = tmpDir.resolve("agent.ckpt")
      val interCkpt = tmpDir.resolve("inter.ckpt")
      engine.prepare(
        PrepareEngineContext(
          plan = plan,
          serverStatePath = serverCkpt,
          agentStatePath = agentCkpt,
          interStatePath = interCkpt,
        )
      )

      return@runBlocking PreparationResult(
        interState = storage.upload(interCkpt, args.interState),
        agentState = storage.upload(agentCkpt, args.agentState)
      )
    } catch (e: Exception) {
      log.error("Prepare failed", e)
      throw nonRetryable(e)
    } finally {
      tmpDir.toFile().deleteRecursively()
    }
  }

  override fun finalize(args: FinalizationArgs): FinalizationResult = runBlocking(Dispatchers.IO) {
    log.debug("Executing finalize phase with args: {}", args)
    val tmpDir = createTmpDir("${args.taskId}/finalize").toPath()
    try {
      val storage = createArtifactStorage(args.storage, ctx.artifactStorageMirror)
      val engine = engines.create(args.engine.type)
      // todo: make local caching
      val plan = storage.read(args.plan)
      val serverCkpt = tmpDir.resolve("server.ckpt")
      engine.finalize(
        FinalizeEngineContext(
          plan = plan,
          aggrStatePath = storage.download(args.aggrState, tmpDir.resolve("aggr.ckpt")),
          interStatePath = storage.download(args.interState, tmpDir.resolve("inter.ckpt")),
          serverStatePath = serverCkpt,
        )
      )

      return@runBlocking FinalizationResult(
        serverState = storage.upload(serverCkpt, args.serverState),
      )
    } catch (e: Exception) {
      log.error("Prepare failed", e)
      throw nonRetryable(e)
    } finally {
      tmpDir.toFile().deleteRecursively()
    }
  }

  override fun aggregate(args: AggregationArgs): AggregationResult = runBlocking(Dispatchers.IO) {
    log.debug("Executing aggregation with args: {}", args)
    try {
      val storage = createArtifactStorage(args.storage, ctx.artifactStorageMirror)
      val engine = engines.create(args.engine.type)
      log.debug("Reading plan from storage: {}", args.plan)
      val plan = storage.read(args.plan)
      log.debug("Reading checkpoints from storage: {}", args.agentStates)
      val checkpoints = storage.read(args.agentStates).map { it.content }
      log.debug("Executing aggregation")
      val aggregatedBytes = engine.aggregate(plan, checkpoints)
      log.debug("Writing aggregation result to storage")
      AggregationResult(aggrState = storage.write(args.aggrState, aggregatedBytes)).also {
        log.debug("Aggregation completed successfully: {}", it)
      }
    } catch (e: Exception) {
      log.error("Aggregation failed", e)
      throw nonRetryable(e)
    }
  }

  override fun extractAgentPlan(args: AgentPlanArgs): AgentPlanResult = runBlocking(Dispatchers.IO) {
    log.debug("Executing client plan extraction with args: {}", args)
    try {
      val storage = createArtifactStorage(args.storage, ctx.artifactStorageMirror)
      val engine = engines.create(args.engine.type)
      log.debug("Reading server plan from storage : {}", args.plan)
      val plan = storage.read(args.plan)
      log.debug("Building client plan")
      val clientPlan = engine.createAgentPlan(plan, args.iterationNumber)
      log.debug("Writing client plan to storage")
      val result = AgentPlanResult(
        plan = storage.write(args.clientPlan, clientPlan)
      )

      log.debug("Client plan extraction completed successfully: {}", result)
      result
    } catch (e: Exception) {
      log.error("Client plan extraction failed", e)
      throw nonRetryable(e)
    }
  }

  private fun createTmpDir(prefix: String) = ctx.tmpDir.resolve(prefix).toFile().apply {
    if (exists()) {
      deleteRecursively()
    }

    require(mkdirs())
  }
}
