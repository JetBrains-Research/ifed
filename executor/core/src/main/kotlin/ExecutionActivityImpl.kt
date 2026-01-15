package org.jetbrains.ifed.executor.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.jetbrains.ifed.artifactStorage.factory.createArtifactStorage
import org.jetbrains.ifed.common.temporal.nonRetryable
import org.jetbrains.ifed.engine.api.AggregateEngineContext
import org.jetbrains.ifed.engine.api.FinalizeEngineContext
import org.jetbrains.ifed.engine.api.InitEngineContext
import org.jetbrains.ifed.engine.api.PrepareEngineContext
import org.jetbrains.ifed.executor.api.*
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.nio.file.Path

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
      val initState = tmpDir.resolve("init.state")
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
      val serverState = storage.download(args.serverState, tmpDir.resolve("server.state"))
      val agentState = tmpDir.resolve("agent.state")
      val interState = tmpDir.resolve("inter.state")
      engine.prepare(
        PrepareEngineContext(
          plan = plan,
          serverStatePath = serverState,
          agentStatePath = agentState,
          interStatePath = interState,
        )
      )

      return@runBlocking PreparationResult(
        interState = storage.upload(interState, args.interState),
        agentState = storage.upload(agentState, args.agentState)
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
      val serverState = tmpDir.resolve("server.state")
      engine.finalize(
        FinalizeEngineContext(
          plan = plan,
          aggrStatePath = storage.download(args.aggrState, tmpDir.resolve("aggr.state")),
          interStatePath = storage.download(args.interState, tmpDir.resolve("inter.state")),
          serverStatePath = serverState,
        )
      )

      return@runBlocking FinalizationResult(
        serverState = storage.upload(serverState, args.serverState),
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
    val prefix = if (args.taskId.isEmpty()) "aggregate" else "${args.taskId}/aggregate"
    val tmpDir = createTmpDir(prefix).toPath()
    try {
      val storage = createArtifactStorage(args.storage, ctx.artifactStorageMirror)
      val engine = engines.create(args.engine.type)
      log.debug("Reading plan from storage: {}", args.plan)
      val plan = storage.read(args.plan)
      log.debug("Reading states from storage: {}", args.agentStates)

      // Download agent states to temporary files
      val agentStateChannel = storage.read(args.agentStates)
      val agentStatePaths = mutableListOf<Path>()
      var index = 0
      for (artifactItem in agentStateChannel) {
        val statePath = tmpDir.resolve("agent_state_$index.bin")
        storage.download(artifactItem.ref, statePath)
        agentStatePaths.add(statePath)
        index++
      }

      log.debug("Executing aggregation with {} agent states", agentStatePaths.size)
      val aggrStatePath = tmpDir.resolve("aggr.state")
      engine.aggregate(
        AggregateEngineContext(
          plan = plan,
          agentStatePaths = agentStatePaths,
          aggrStatePath = aggrStatePath,
        )
      )

      log.debug("Writing aggregation result to storage")
      AggregationResult(aggrState = storage.upload(aggrStatePath, args.aggrState)).also {
        log.debug("Aggregation completed successfully: {}", it)
      }
    } catch (e: Exception) {
      log.error("Aggregation failed", e)
      throw nonRetryable(e)
    } finally {
      tmpDir.toFile().deleteRecursively()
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

    if (!exists()) {
      require(mkdirs()) { "Failed to create directory: $this" }
    }
  }
}
