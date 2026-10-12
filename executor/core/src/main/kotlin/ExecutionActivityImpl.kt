package org.jetbrains.ifed.executor.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorage
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.artifactStorage.factory.createArtifactStorage
import org.jetbrains.ifed.artifactStorage.gcp.client.GcsStorageProvider
import org.jetbrains.ifed.common.std.deleteRecursivelyNoFollow
import org.jetbrains.ifed.common.temporal.nonRetryableIfPermanent
import org.jetbrains.ifed.common.temporal.withActivityHeartbeat
import org.jetbrains.ifed.engine.api.server.*
import org.jetbrains.ifed.executor.api.*
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

class ExecutionActivityImpl(
  private val engines: ServerEngineFactory,
  private val tmpDir: Path,
  private val maxAgentStateBytes: Long = MAX_AGENT_STATE_BYTES,
) : ExecutionActivity, AutoCloseable {
  companion object {
    val log: Logger = LoggerFactory.getLogger(ExecutionActivityImpl::class.java)
  }

  private val storageCache = ConcurrentHashMap<ArtifactStorageSpec, ArtifactStorage>()
  private val planCache = ConcurrentHashMap<ArtifactReference, Path>()

  private fun getStorage(spec: ArtifactStorageSpec): ArtifactStorage =
    storageCache.computeIfAbsent(spec) { createArtifactStorage(it) }

  init {
    require(maxAgentStateBytes > 0) { "maxAgentStateBytes must be positive" }
    GcsStorageProvider.register()
  }

  override fun init(args: InitArgs) = withActivityHeartbeat {
    log.debug("Executing init phase with args: {}", args)
    val tmpDir = createTmpDir("${args.taskId}/init").toPath()
    try {
      val storage = getStorage(args.storage)
      val engine = engines.create(args.engine.type)
      val initState = tmpDir.resolve("init.state")
      val (planPath, agentPlanPath) = coroutineScope {
        val pp = async { getCachedPlan(storage, args.plan, tmpDir) }
        val ap = async { getCachedPlan(storage, args.agentPlan, tmpDir) }
        pp.await() to ap.await()
      }
      engine.init(
        InitEngineContext(
          planPath = planPath.toString(),
          serverStatePath = initState.toString(),
          agentPlanPath = agentPlanPath.toString(),
          taskId = args.taskId,
        )
      )

      warnIfEmpty(initState, "init", args.taskId)
      val serverState = storage.upload(initState, args.serverState)
      InitResult(serverState)
    } catch (e: Exception) {
      log.error("Init failed", e)
      nonRetryableIfPermanent(e)
    } finally {
      deleteRecursivelyNoFollow(tmpDir)
    }
  }

  override fun prepare(args: PreparationArgs): PreparationResult = withActivityHeartbeat {
    log.debug("Executing prepare phase with args: {}", args)
    val tmpDir = createTmpDir("${args.taskId}/prepared").toPath()
    try {
      val storage = getStorage(args.storage)
      val engine = engines.create(args.engine.type)
      val agentState = tmpDir.resolve("agent.state")
      val interState = tmpDir.resolve("inter.state")
      val metricsSinkPath = if (args.collectMetrics) tmpDir.resolve("metrics.json") else null
      val (serverState, planPath) = coroutineScope {
        val ss = async { storage.download(args.serverState, tmpDir.resolve("server.state")) }
        val pp = async { getCachedPlan(storage, args.plan, tmpDir) }
        ss.await() to pp.await()
      }
      engine.prepare(
        PrepareEngineContext(
          planPath = planPath.toString(),
          serverStatePath = serverState.toString(),
          agentStatePath = agentState.toString(),
          interStatePath = interState.toString(),
          taskId = args.taskId,
          metricsSinkPath = metricsSinkPath?.toString(),
        )
      )

      warnIfEmpty(agentState, "prepare/agentState", args.taskId)
      warnIfEmpty(interState, "prepare/interState", args.taskId)
      val (interRef, agentRef) = coroutineScope {
        val i = async { storage.upload(interState, args.interState) }
        val a = async { storage.upload(agentState, args.agentState) }
        i.await() to a.await()
      }
      val metricsArtifact = metricsSinkPath?.takeIf { it.toFile().length() > 0L }
        ?.let { storage.upload(it, "${args.agentState}.prepare.metrics") }
      return@withActivityHeartbeat PreparationResult(
        interState = interRef,
        agentState = agentRef,
        metricsArtifact = metricsArtifact,
      )
    } catch (e: Exception) {
      log.error("Prepare failed", e)
      nonRetryableIfPermanent(e)
    } finally {
      deleteRecursivelyNoFollow(tmpDir)
    }
  }

  override fun finalize(args: FinalizationArgs): FinalizationResult = withActivityHeartbeat {
    log.debug("Executing finalize phase with args: {}", args)
    val tmpDir = createTmpDir("${args.taskId}/finalize").toPath()
    try {
      val storage = getStorage(args.storage)
      val engine = engines.create(args.engine.type)
      val serverState = tmpDir.resolve("server.state")
      val metricsSinkPath = if (args.collectMetrics) tmpDir.resolve("metrics.json") else null
      val (aggrState, interState, planPath) = coroutineScope {
        val aggr = async { storage.download(args.aggrState, tmpDir.resolve("aggr.state")) }
        val inter = async { storage.download(args.interState, tmpDir.resolve("inter.state")) }
        val pp = async { getCachedPlan(storage, args.plan, tmpDir) }
        Triple(aggr.await(), inter.await(), pp.await())
      }
      engine.finalize(
        FinalizeEngineContext(
          planPath = planPath.toString(),
          aggrStatePath = aggrState.toString(),
          interStatePath = interState.toString(),
          serverStatePath = serverState.toString(),
          taskId = args.taskId,
          metricsSinkPath = metricsSinkPath?.toString(),
        )
      )

      warnIfEmpty(serverState, "finalize", args.taskId)
      val metricsArtifact = metricsSinkPath?.takeIf { it.toFile().length() > 0L }
        ?.let { storage.upload(it, "${args.serverState}.finalize.metrics") }
      return@withActivityHeartbeat FinalizationResult(
        serverState = storage.upload(serverState, args.serverState),
        metricsArtifact = metricsArtifact,
      )
    } catch (e: Exception) {
      log.error("Finalize failed", e)
      nonRetryableIfPermanent(e)
    } finally {
      deleteRecursivelyNoFollow(tmpDir)
    }
  }

  override fun aggregate(args: AggregationArgs): AggregationResult = withActivityHeartbeat {
    log.debug("Executing aggregation with args: {}", args)
    val tmpDir = createTmpDir(if (args.taskId.isEmpty()) "aggregate" else "${args.taskId}/aggregate").toPath()
    try {
      val storage = getStorage(args.storage)
      val engine = engines.create(args.engine.type)
      log.debug("Reading plan from storage: {}", args.plan)
      log.debug("Reading states from storage: {}", args.agentStates)
      val aggrStatePath = tmpDir.resolve("aggr.state")
      val metricsSinkPath = if (args.collectMetrics) tmpDir.resolve("metrics.json") else null
      val (agentStatePaths, planPath) = coroutineScope {
        val states = async { args.agentStates.download(storage, tmpDir, maxBytes = maxAgentStateBytes) }
        val pp = async { getCachedPlan(storage, args.plan, tmpDir) }
        states.await() to pp.await()
      }
      log.debug("Executing aggregation with {} agent states", agentStatePaths.size)
      engine.aggregate(
        AggregateEngineContext(
          planPath = planPath.toString(),
          agentStatePaths = agentStatePaths.map { it.toString() },
          aggrStatePath = aggrStatePath.toString(),
          taskId = args.taskId,
          metricsSinkPath = metricsSinkPath?.toString(),
        )
      )

      warnIfEmpty(aggrStatePath, "aggregate", args.taskId)
      log.debug("Writing aggregation result to storage")
      val metricsArtifact = metricsSinkPath?.takeIf { it.toFile().length() > 0L }
        ?.let { storage.upload(it, "${args.aggrState}.aggregate.metrics") }
      AggregationResult(
        aggrState = storage.upload(aggrStatePath, args.aggrState),
        metricsArtifact = metricsArtifact,
      ).also {
        log.debug("Aggregation completed successfully: {}", it)
      }
    } catch (e: Exception) {
      log.error("Aggregation failed", e)
      nonRetryableIfPermanent(e)
    } finally {
      deleteRecursivelyNoFollow(tmpDir)
    }
  }

  private suspend fun getCachedPlan(storage: ArtifactStorage, plan: ArtifactReference, targetDir: Path): Path {
    return planCache.computeIfAbsent(plan) { ref ->
      val planDir = tmpDir.resolve("plan-cache")
      planDir.toFile().mkdirs()
      val planPath = planDir.resolve("plan-${ref.checksum.take(12)}")
      runBlocking(Dispatchers.IO) {
        storage.download(ref, planPath)
      }
    }
  }

  override fun close() {
    storageCache.values.forEach { it.close() }
    storageCache.clear()
    planCache.values.forEach { it.toFile().delete() }
    planCache.clear()
  }

  private fun warnIfEmpty(path: Path, phase: String, taskId: String) {
    val size = path.toFile().length()
    if (size == 0L) {
      log.warn("Empty state file after {}: task={}, path={}", phase, taskId, path)
    }
  }

  // Unique leaf: overlapping invocations of the same task+phase must not wipe each other's scratch.
  private fun createTmpDir(prefix: String): File {
    val parent = tmpDir.resolve(prefix)
    Files.createDirectories(parent)
    return Files.createTempDirectory(parent, "run-").toFile()
  }
}
