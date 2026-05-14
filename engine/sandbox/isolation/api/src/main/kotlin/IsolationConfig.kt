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
  init {
    require(memoryLimitMb > 0) { "memoryLimitMb must be positive: $memoryLimitMb" }
    require(cpuLimit > 0) { "cpuLimit must be positive: $cpuLimit" }
    require(pidsLimit >= 0) { "pidsLimit must be non-negative: $pidsLimit" }
  }

  fun jvmResourceFlags(tmpDir: Path) = listOf(
    "-Xmx${memoryLimitMb}m",
    "-XX:MaxDirectMemorySize=${memoryLimitMb / 2}m",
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
