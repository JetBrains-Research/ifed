package org.jetbrains.ifed.agent.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import oshi.SystemInfo
import oshi.hardware.CentralProcessor
import oshi.software.os.OperatingSystem
import kotlin.coroutines.coroutineContext
import kotlin.math.max
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

interface SystemLoadDetector {
  suspend fun waitForLowLoad()
  suspend fun waitForHighLoad()
}

class SystemLoadDetectorNoOp : SystemLoadDetector {
  override suspend fun waitForLowLoad() {}
  override suspend fun waitForHighLoad() = delay(Duration.INFINITE)
}

/**
 * Configuration for load detection profiles.
 */
data class LoadProfile(
  val loadThresholdPerc: Float,
  val loadPeriod: Duration,
  val pollInterval: Duration,
)

/**
 * Monitors CPU load using OSHI library for cross-platform support (Linux, macOS, Windows).
 */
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

/**
 * CPU-aware system load detector that monitors system load and waits for appropriate conditions.
 */
class CpuAwareSystemLoadDetector(
  private val idleProfile: LoadProfile = LoadProfile(
    loadThresholdPerc = 20f,
    loadPeriod = 5000.milliseconds,
    pollInterval = 1000.milliseconds
  ),
  private val busyProfile: LoadProfile = LoadProfile(
    loadThresholdPerc = 80f,
    loadPeriod = 5000.milliseconds,
    pollInterval = 1000.milliseconds
  ),
  private val excludePid: Long? = null
) : SystemLoadDetector {

  companion object {
    private val log = LoggerFactory.getLogger(CpuAwareSystemLoadDetector::class.java)
  }

  private val cpuLoadStatistics = CpuLoadStatistics()

  override suspend fun waitForLowLoad() {
    log.debug("Waiting for system idle with config: $idleProfile")
    waitFor(idleProfile, null) { busyPerc ->
      if (busyPerc <= idleProfile.loadThresholdPerc) ConditionResult.MET else ConditionResult.UNMET
    }
    log.debug("System is idle according to $idleProfile")
  }

  override suspend fun waitForHighLoad() {
    log.debug("Waiting for system busy with config: $busyProfile")
    val conditionSet = waitFor(busyProfile, excludePid) { busyPerc ->
      if (busyPerc >= busyProfile.loadThresholdPerc) ConditionResult.MET else ConditionResult.UNMET
    }

    if (conditionSet) {
      log.debug("System is busy according to $busyProfile")
    }
  }

  private suspend fun waitFor(
    profile: LoadProfile,
    excludePid: Long?,
    condition: suspend (Double) -> ConditionResult
  ): Boolean = withContext(Dispatchers.IO) {
    var (startBusy, startIdle) = cpuLoadStatistics.getTotalBusyAndIdleCount()
    var startProcBusy = excludePid?.let { cpuLoadStatistics.getProcessBusyCount(excludePid) } ?: 0
    var conditionPeriod = Duration.ZERO

    while (conditionPeriod < profile.loadPeriod && coroutineContext.isActive) {
      delay(profile.pollInterval)
      val (endBusy, endIdle) = cpuLoadStatistics.getTotalBusyAndIdleCount()
      val endProcBusy = excludePid?.let { cpuLoadStatistics.getProcessBusyCount(excludePid) } ?: 0
      val idlePeriod = endIdle - startIdle
      val busyPeriod = endBusy - startBusy
      val procBusyPeriod = max(endProcBusy - startProcBusy, 0)
      val busyPeriodExcludingProc = max(busyPeriod - procBusyPeriod, 0)
      val totalPeriod = max(busyPeriod + idlePeriod, 1)
      val busyPerc = busyPeriodExcludingProc * 100.0 / totalPeriod

      when (condition(busyPerc)) {
        ConditionResult.MET -> conditionPeriod += profile.pollInterval
        ConditionResult.UNMET -> conditionPeriod = Duration.ZERO
        ConditionResult.BREAK -> return@withContext false
      }

      startBusy = endBusy
      startIdle = endIdle
      startProcBusy = endProcBusy
    }

    return@withContext true
  }

  private enum class ConditionResult {
    UNMET,
    MET,
    BREAK,
  }
}
