package org.jetbrains.ifed.agent.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.jetbrains.ifed.agent.api.CpuStatsSource
import org.jetbrains.ifed.engine.sandbox.pool.WorkloadPidObserver
import org.slf4j.LoggerFactory
import kotlin.math.max
import kotlin.time.Duration

interface SystemLoadDetector {
  suspend fun waitForLowLoad()
  suspend fun waitForHighLoad()
}

class SystemLoadDetectorNoOp : SystemLoadDetector {
  override suspend fun waitForLowLoad() {}
  override suspend fun waitForHighLoad() = delay(Duration.INFINITE)
}

data class LoadProfile(
  val loadThresholdPerc: Float,
  val loadPeriod: Duration,
  val pollInterval: Duration,
)

data class CpuAwareSystemLoadDetectorConfig(
  val idleProfile: LoadProfile,
  val busyProfile: LoadProfile,
)

interface WorkloadPidProvider {
  suspend fun getPids(): List<Long>
}

class WorkloadPidCollector : WorkloadPidProvider, WorkloadPidObserver {
  private val mutex = Mutex()
  private val pids = mutableListOf<Long>()
  override suspend fun getPids(): List<Long> = mutex.withLock { pids.toList() }
  override suspend fun addPid(pid: Long) = mutex.withLock {
    pids += pid
  }

  override suspend fun removePid(pid: Long) = mutex.withLock {
    pids -= pid
  }
}

class CpuAwareSystemLoadDetector(
  private val config: CpuAwareSystemLoadDetectorConfig,
  private val workloadPids: WorkloadPidProvider,
  private val cpuLoadStatistics: CpuStatsSource,
) : SystemLoadDetector {
  companion object {
    private val log = LoggerFactory.getLogger(CpuAwareSystemLoadDetector::class.java)

    /**
     * Probes the CPU counters once and returns `null` when they are unavailable, so the caller can fall back
     * to [SystemLoadDetectorNoOp] instead of failing agent creation. A native-backed source can fail to link
     * at all — for instance an oshi reading counters through a JNA that cannot initialize in a process that
     * already loaded jnidispatch in another classloader — and that surfaces as an [Error], which no
     * `catch (e: Exception)` upstream would contain.
     */
    fun createOrNull(
      config: CpuAwareSystemLoadDetectorConfig,
      workloadPids: WorkloadPidProvider,
      cpuLoadStatistics: CpuStatsSource,
    ): CpuAwareSystemLoadDetector? = try {
      cpuLoadStatistics.getTotalBusyAndIdleCount()
      cpuLoadStatistics.getProcessBusyCount(ProcessHandle.current().pid())
      CpuAwareSystemLoadDetector(config, workloadPids, cpuLoadStatistics)
    } catch (t: Throwable) {
      log.warn("CPU load statistics are unavailable, the load-aware scheduler cannot start: {}", t.toString())
      null
    }
  }

  // Sampling failed at runtime: from here on this detector behaves like SystemLoadDetectorNoOp, so a native
  // failure degrades the scheduler instead of killing the round loop that races these two waits.
  @Volatile
  private var degraded = false

  override suspend fun waitForLowLoad() {
    if (degraded) return
    log.debug("Waiting for system idle with config: {}", config.idleProfile)
    val conditionSet = waitFor(config.idleProfile) { busyPerc ->
      if (busyPerc <= config.idleProfile.loadThresholdPerc) ConditionResult.MET else ConditionResult.UNMET
    }
    if (conditionSet) {
      log.debug("System is idle according to {}", config.idleProfile)
    }
  }

  override suspend fun waitForHighLoad() {
    if (degraded) return delay(Duration.INFINITE)
    log.debug("Waiting for system busy with config: {}", config.busyProfile)
    val conditionSet = waitFor(config.busyProfile) { busyPerc ->
      if (busyPerc >= config.busyProfile.loadThresholdPerc) ConditionResult.MET else ConditionResult.UNMET
    }

    when {
      conditionSet -> log.debug("System is busy according to {}", config.busyProfile)
      // never report a load spike we cannot observe: that would cancel every round of the agent
      degraded -> delay(Duration.INFINITE)
    }
  }

  private suspend fun waitFor(
    profile: LoadProfile,
    condition: suspend (Double) -> ConditionResult
  ): Boolean = withContext(Dispatchers.IO) {
    var (startBusy, startIdle) = sample() ?: return@withContext false
    var startWorkloadBusy = sampleWorkload() ?: return@withContext false
    var conditionPeriod = Duration.ZERO

    while (conditionPeriod < profile.loadPeriod && coroutineContext.isActive) {
      delay(profile.pollInterval)
      val (endBusy, endIdle) = sample() ?: return@withContext false
      val endProcBusy = sampleWorkload() ?: return@withContext false
      val idlePeriod = endIdle - startIdle
      val busyPeriod = endBusy - startBusy
      val procBusyPeriod = max(endProcBusy - startWorkloadBusy, 0)
      val busyPeriodExcludingWorkload = max(busyPeriod - procBusyPeriod, 0)
      val totalPeriod = max(busyPeriod + idlePeriod, 1)
      val busyPerc = busyPeriodExcludingWorkload * 100.0 / totalPeriod

      when (condition(busyPerc)) {
        ConditionResult.MET -> conditionPeriod += profile.pollInterval
        ConditionResult.UNMET -> conditionPeriod = Duration.ZERO
        ConditionResult.BREAK -> return@withContext false
      }

      startBusy = endBusy
      startIdle = endIdle
      startWorkloadBusy = endProcBusy
    }

    return@withContext true
  }

  private fun sample(): Pair<Long, Long>? = contained { cpuLoadStatistics.getTotalBusyAndIdleCount() }

  private suspend fun sampleWorkload(): Long? {
    val pids = workloadPids.getPids()
    return contained { pids.sumOf { cpuLoadStatistics.getProcessBusyCount(it) } }
  }

  private inline fun <T : Any> contained(read: () -> T): T? = try {
    read()
  } catch (t: Throwable) {
    if (!degraded) {
      degraded = true
      log.warn("CPU load statistics stopped working, the load-aware scheduler is disabled: {}", t.toString())
    }
    null
  }

  private enum class ConditionResult {
    UNMET,
    MET,
    BREAK,
  }
}
