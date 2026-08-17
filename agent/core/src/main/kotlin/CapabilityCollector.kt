package org.jetbrains.ifed.agent.core

import org.jetbrains.ifed.agent.core.CapabilityCollector.collectHardware
import org.jetbrains.ifed.agent.core.CapabilityCollector.collectSystem
import org.jetbrains.ifed.common.std.Os
import org.jetbrains.ifed.common.std.Platform
import org.jetbrains.ifed.common.types.HardwareCapabilities
import org.jetbrains.ifed.common.types.SystemCapabilities
import oshi.SystemInfo
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
 * Collects agent capabilities in stages:
 * 1. [collectSystem] — OS, arch, libc. Needed early for dependency resolution.
 * 2. [collectHardware] — CPU, memory, disk, GPU. Uses sandbox config limits.
 * 3. Engine capabilities come from sandbox diagnostics (not collected here).
 */
object CapabilityCollector {

  fun collectSystem(): SystemCapabilities = SystemCapabilities(
    os = normalizeOs(System.getProperty("os.name", "unknown")),
    arch = System.getProperty("os.arch", "unknown"),
    libc = detectLibc(),
  )

  fun collectHardware(memoryLimitMb: Int, cpuLimit: Int, workDir: Path): HardwareCapabilities {
    val si = SystemInfo()
    val diskAvailableMb = tryOrNull {
      val store = Files.getFileStore(workDir)
      store.usableSpace / (1024 * 1024)
    }
    val gpuInfo = tryOrNull { si.hardware.graphicsCards.firstOrNull() }

    return HardwareCapabilities(
      cpuCount = cpuLimit,
      memoryMb = memoryLimitMb,
      diskAvailableMb = diskAvailableMb,
      gpu = gpuInfo != null,
      gpuName = gpuInfo?.name,
      gpuMemoryMb = gpuInfo?.let { it.vRam / (1024 * 1024) }?.takeIf { it > 0 },
    )
  }
}

private fun normalizeOs(raw: String): String {
  val lower = raw.lowercase()
  return when {
    lower.contains("mac") || lower.contains("darwin") -> "macos"
    lower.contains("linux") -> "linux"
    lower.contains("windows") -> "windows"
    else -> lower
  }
}

private fun detectLibc(): String? {
  if (Platform.os != Os.LINUX) return null
  return try {
    val process = ProcessBuilder("/usr/bin/ldd", "--version").redirectErrorStream(true).start()
    if (!process.waitFor(5, TimeUnit.SECONDS)) {
      process.destroyForcibly()
      return null
    }
    val output = process.inputStream.bufferedReader().readText().lowercase()
    when {
      output.contains("musl") -> "musl"
      output.contains("gnu") || output.contains("glibc") -> "glibc"
      else -> null
    }
  } catch (_: Exception) {
    null
  }
}

// Throwable, not Exception: oshi reads hardware through JNA on Windows and Linux, and an unloadable JNA
// raises UnsatisfiedLinkError — capability detection may degrade, but it must not fail agent creation.
private inline fun <T> tryOrNull(block: () -> T): T? =
  try { block() } catch (_: Throwable) { null }
