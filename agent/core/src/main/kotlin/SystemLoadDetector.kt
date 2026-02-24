package org.jetbrains.ifed.agent.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.jetbrains.ifed.engine.sandbox.pool.WorkloadPidObserver
import org.slf4j.LoggerFactory
import oshi.SystemInfo
import oshi.hardware.CentralProcessor
import oshi.software.os.OperatingSystem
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

class CpuLoadStatistics(
  private val sys: SystemInfo = SystemInfo(),
  private val os: OperatingSystem = sys.operatingSystem,
  private val proc: CentralProcessor = sys.hardware.processor
) {
  fun getTotalBusyAndIdleCount(): Pair<Long, Long> {
    val times = proc.systemCpuLoadTicks
    val timeInLoad = times[CentralProcessor.TickType.USER.index] + times[CentralProcessor.TickType.SYSTEM.index]
    val timeInIdle = times[CentralProcessor.TickType.IDLE.index] + times[CentralProcessor.TickType.IOWAIT.index]
    return timeInLoad to timeInIdle
  }

  fun getProcessBusyCount(pid: Long): Long {
    val process = os.getProcess(pid.toInt()) ?: return 0L
    return process.userTime + process.kernelTime
  }
}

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
) : SystemLoadDetector {
  companion object {
    private val log = LoggerFactory.getLogger(CpuAwareSystemLoadDetector::class.java)
  }

  private val cpuLoadStatistics = CpuLoadStatistics()

  override suspend fun waitForLowLoad() {
    log.debug("Waiting for system idle with config: {}", config.idleProfile)
    waitFor(config.idleProfile) { busyPerc ->
      if (busyPerc <= config.idleProfile.loadThresholdPerc) ConditionResult.MET else ConditionResult.UNMET
    }
    log.debug("System is idle according to {}", config.idleProfile)
  }

  override suspend fun waitForHighLoad() {
    log.debug("Waiting for system busy with config: {}", config.busyProfile)
    val conditionSet = waitFor(config.busyProfile) { busyPerc ->
      if (busyPerc >= config.busyProfile.loadThresholdPerc) ConditionResult.MET else ConditionResult.UNMET
    }

    if (conditionSet) {
      log.debug("System is busy according to {}", config.busyProfile)
    }
  }

  private suspend fun waitFor(
    profile: LoadProfile,
    condition: suspend (Double) -> ConditionResult
  ): Boolean = withContext(Dispatchers.IO) {
    var (startBusy, startIdle) = cpuLoadStatistics.getTotalBusyAndIdleCount()
    var startWorkloadBusy = workloadPids.getPids().sumOf { cpuLoadStatistics.getProcessBusyCount(it) }
    var conditionPeriod = Duration.ZERO

    while (conditionPeriod < profile.loadPeriod && coroutineContext.isActive) {
      delay(profile.pollInterval)
      val (endBusy, endIdle) = cpuLoadStatistics.getTotalBusyAndIdleCount()
      val endProcBusy = workloadPids.getPids().sumOf { cpuLoadStatistics.getProcessBusyCount(it) }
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

  private enum class ConditionResult {
    UNMET,
    MET,
    BREAK,
  }
}
