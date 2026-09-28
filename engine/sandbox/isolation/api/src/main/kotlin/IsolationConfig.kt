package org.jetbrains.ifed.engine.sandbox.isolation.api

import java.nio.file.Path

data class IsolationConfig(
  val memoryLimitMb: Int,
  val cpuLimit: Int,
  val readablePaths: List<Path> = emptyList(),
  val writablePaths: List<Path> = emptyList(),
  val executablePaths: List<Path> = emptyList(),
  val pidsLimit: Int = 128,
  val gpuEnabled: Boolean = false,
) {
  private val heapLimitMb = memoryLimitMb / 4
  private val directMemoryLimitMb = memoryLimitMb / 16
  private val materializationLimitMb = heapLimitMb / 2

  init {
    require(memoryLimitMb >= 16) { "memoryLimitMb must be at least 16 to allocate positive internal budgets" }
    require(cpuLimit > 0) { "cpuLimit must be positive: $cpuLimit" }
    require(pidsLimit >= 0) { "pidsLimit must be non-negative: $pidsLimit" }
  }

  fun jvmResourceFlags(tmpDir: Path, memoryLimitEnforced: Boolean = false) = listOf(
    "-Xmx${heapLimitMb}m",
    "-XX:MaxDirectMemorySize=${directMemoryLimitMb}m",
    "-XX:+ExitOnOutOfMemoryError",
    "-Difed.worker.memoryLimitMb=$memoryLimitMb",
    "-Difed.worker.directMemoryLimitMb=$directMemoryLimitMb",
    "-Difed.worker.materializationLimitBytes=${materializationLimitMb.toLong() * 1024 * 1024}",
    "-Difed.worker.memoryLimitEnforced=$memoryLimitEnforced",
    "-XX:ActiveProcessorCount=$cpuLimit",
    "-Djava.io.tmpdir=$tmpDir",
    "-Djava.awt.headless=true",
    "-Dchronicle.analytics.disable=true",
    "-XX:-UsePerfData",
    "-XX:+DisableAttachMechanism",
  )

  fun forWorker(
    javaHome: Path,
    systemReadablePaths: List<Path>,
    inputDir: Path,
    libDir: Path,
    outputDir: Path,
    socketDir: Path,
    tmpDir: Path,
    envDir: Path,
  ) = copy(
    readablePaths = systemReadablePaths + readablePaths + listOf(inputDir, libDir, envDir),
    writablePaths = writablePaths + listOf(outputDir, socketDir, tmpDir),
    executablePaths = executablePaths + listOf(javaHome.resolve("bin/java")),
  )
}
