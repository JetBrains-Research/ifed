package org.jetbrains.ifed.executor.core

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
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
import org.jetbrains.ifed.engine.api.server.*
import org.jetbrains.ifed.executor.api.*
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

class ExecutionActivityImpl(
  private val engines: ServerEngineFactory,
  private val tmpDir: Path,
) : ExecutionActivity, AutoCloseable {
  companion object {
    val log: Logger = LoggerFactory.getLogger(ExecutionActivityImpl::class.java)
    private val mapper = jacksonObjectMapper()
    private const val MAX_METRICS_FILE_BYTES = 1_048_576L
    private const val MAX_METRICS_ENTRIES = 256
    private const val MAX_METRICS_KEY_LENGTH = 128
    private val METRICS_KEY_STRIP = Regex("[\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}]")
  }

  private val storageCache = ConcurrentHashMap<ArtifactStorageSpec, ArtifactStorage>()
  private val planCache = ConcurrentHashMap<ArtifactReference, Path>()

  private fun getStorage(spec: ArtifactStorageSpec): ArtifactStorage =
    storageCache.computeIfAbsent(spec) { createArtifactStorage(it) }

  init {
    GcsStorageProvider.register()
  }

  override fun init(args: InitArgs) = runBlocking(Dispatchers.IO) {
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

  override fun prepare(args: PreparationArgs): PreparationResult = runBlocking(Dispatchers.IO) {
    log.debug("Executing prepare phase with args: {}", args)
    val tmpDir = createTmpDir("${args.taskId}/prepared").toPath()
    try {
      val storage = getStorage(args.storage)
      val engine = engines.create(args.engine.type)
      val agentState = tmpDir.resolve("agent.state")
      val interState = tmpDir.resolve("inter.state")
      val metricsPath = tmpDir.resolve("prepare.metrics.json")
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
          metricsPath = metricsPath.toString(),
        )
      )

      warnIfEmpty(agentState, "prepare/agentState", args.taskId)
      warnIfEmpty(interState, "prepare/interState", args.taskId)
      val metrics = readMetrics(metricsPath)
      val (interRef, agentRef) = coroutineScope {
        val i = async { storage.upload(interState, args.interState) }
        val a = async { storage.upload(agentState, args.agentState) }
        i.await() to a.await()
      }
      return@runBlocking PreparationResult(
        interState = interRef,
        agentState = agentRef,
        metrics = metrics,
      )
    } catch (e: Exception) {
      log.error("Prepare failed", e)
      nonRetryableIfPermanent(e)
    } finally {
      deleteRecursivelyNoFollow(tmpDir)
    }
  }

  override fun finalize(args: FinalizationArgs): FinalizationResult = runBlocking(Dispatchers.IO) {
    log.debug("Executing finalize phase with args: {}", args)
    val tmpDir = createTmpDir("${args.taskId}/finalize").toPath()
    try {
      val storage = getStorage(args.storage)
      val engine = engines.create(args.engine.type)
      val serverState = tmpDir.resolve("server.state")
      val metricsPath = tmpDir.resolve("finalize.metrics.json")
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
          metricsPath = metricsPath.toString(),
        )
      )

      warnIfEmpty(serverState, "finalize", args.taskId)
      val metrics = readMetrics(metricsPath)
      return@runBlocking FinalizationResult(
        serverState = storage.upload(serverState, args.serverState),
        metrics = metrics,
      )
    } catch (e: Exception) {
      log.error("Finalize failed", e)
      nonRetryableIfPermanent(e)
    } finally {
      deleteRecursivelyNoFollow(tmpDir)
    }
  }

  override fun aggregate(args: AggregationArgs): AggregationResult = runBlocking(Dispatchers.IO) {
    log.debug("Executing aggregation with args: {}", args)
    val tmpDir = createTmpDir(if (args.taskId.isEmpty()) "aggregate" else "${args.taskId}/aggregate").toPath()
    try {
      val storage = getStorage(args.storage)
      val engine = engines.create(args.engine.type)
      log.debug("Reading plan from storage: {}", args.plan)
      log.debug("Reading states from storage: {}", args.agentStates)
      val aggrStatePath = tmpDir.resolve("aggr.state")
      val metricsPath = tmpDir.resolve("aggregate.metrics.json")
      val (agentStatePaths, planPath) = coroutineScope {
        val states = async { args.agentStates.download(storage, tmpDir) }
        val pp = async { getCachedPlan(storage, args.plan, tmpDir) }
        states.await() to pp.await()
      }
      log.debug("Executing aggregation with {} agent states", agentStatePaths.size)
      engine.aggregate(
        AggregateEngineContext(
          planPath = planPath.toString(),
          agentStatePaths = agentStatePaths.map { it.toString() },
          aggrStatePath = aggrStatePath.toString(),
          metricsPath = metricsPath.toString(),
        )
      )

      warnIfEmpty(aggrStatePath, "aggregate", args.taskId)
      val metrics = readMetrics(metricsPath)
      log.debug("Writing aggregation result to storage")
      AggregationResult(aggrState = storage.upload(aggrStatePath, args.aggrState), metrics = metrics).also {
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

  // Trust boundary: the metrics file is written by untrusted plan code in the sandbox.
  private fun readMetrics(path: Path): Map<String, Double> {
    if (!Files.exists(path)) return emptyMap()
    return try {
      // Bounded read: never parse more than the cap regardless of on-disk size (avoids TOCTOU via hardlink growth).
      val bytes = Files.newInputStream(path).use { it.readNBytes((MAX_METRICS_FILE_BYTES + 1).toInt()) }
      if (bytes.size > MAX_METRICS_FILE_BYTES) {
        log.warn("Metrics file {} exceeds {} bytes; skipping", path, MAX_METRICS_FILE_BYTES)
        return emptyMap()
      }
      val parsed: Map<String, Double> = mapper.readValue(bytes)
      val sanitized = LinkedHashMap<String, Double>()
      for ((key, value) in parsed) {
        if (value.isNaN() || value.isInfinite()) continue
        val cleanKey = METRICS_KEY_STRIP.replace(key, "").take(MAX_METRICS_KEY_LENGTH)
        if (cleanKey.isEmpty()) continue
        sanitized[cleanKey] = value
        if (sanitized.size >= MAX_METRICS_ENTRIES) {
          log.warn("Metrics file {} has more than {} entries; truncating", path, MAX_METRICS_ENTRIES)
          break
        }
      }
      sanitized
    } catch (e: Exception) {
      log.warn("Failed to read metrics file {}: {}", path, e.message)
      emptyMap()
    }
  }

  private fun warnIfEmpty(path: Path, phase: String, taskId: String) {
    val size = path.toFile().length()
    if (size == 0L) {
      log.warn("Empty state file after {}: task={}, path={}", phase, taskId, path)
    }
  }

  private fun createTmpDir(prefix: String) = tmpDir.resolve(prefix).toFile().apply {
    if (exists()) {
      deleteRecursivelyNoFollow(toPath())
    }

    require(mkdirs())
  }
}
