package org.jetbrains.ifed.agent.hive

import org.jetbrains.ifed.agent.api.CpuStatsSource
import org.jetbrains.ifed.agent.api.GpuInfo
import org.jetbrains.ifed.agent.api.HardwareProbe
import oshi.SystemInfo
import oshi.hardware.CentralProcessor
import oshi.hardware.HardwareAbstractionLayer
import oshi.software.os.OperatingSystem
import java.net.URI
import java.net.URL
import java.util.Collections
import java.util.Properties

/**
 * oshi-backed probes for hosts that resolve oshi themselves — hive, the CLI, and tests.
 *
 * An embedder whose runtime already ships oshi (an IDE, where oshi binds to the IDE's JNA) should not use
 * this module: it implements the same two interfaces against the copy it ships, so neither the oshi version
 * nor the JNA version has to be kept in step with this build. See `agent/api/.../Probes.kt`.
 *
 * oshi is resolved lazily throughout. It reaches for JNA on first access (sysctl on macOS, WMI on Windows),
 * and JNA cannot initialize in a process that already loaded jnidispatch in another classloader. Deferring
 * keeps that failure out of construction, so it surfaces from a call the caller can contain.
 */
private object Oshi {
  val system: SystemInfo by lazy { SystemInfo() }
  val os: OperatingSystem by lazy { system.operatingSystem }
  val hardware: HardwareAbstractionLayer by lazy { system.hardware }
}

class OshiCpuStatsSource : CpuStatsSource {
  private val processor: CentralProcessor by lazy { Oshi.hardware.processor }

  override fun getTotalBusyAndIdleCount(): Pair<Long, Long> {
    val times = processor.systemCpuLoadTicks
    fun tick(type: CentralProcessor.TickType) = unsignedTick(times[type.index])
    val timeInLoad = tick(CentralProcessor.TickType.USER) + tick(CentralProcessor.TickType.SYSTEM)
    val timeInIdle = tick(CentralProcessor.TickType.IDLE) + tick(CentralProcessor.TickType.IOWAIT)
    return timeInLoad to timeInIdle
  }

  override fun getProcessBusyCount(pid: Long): Long {
    val process = Oshi.os.getProcess(pid.toInt()) ?: return 0L
    return process.userTime + process.kernelTime
  }

  override fun describe(): String = describeOshi()
}

class OshiHardwareProbe : HardwareProbe {
  override fun gpu(): GpuInfo? {
    val card = Oshi.hardware.graphicsCards.firstOrNull() ?: return null
    return GpuInfo(name = card.name, memoryMb = card.vRam / (1024 * 1024))
  }

  override fun describe(): String = describeOshi()
}

// macOS reports CPU ticks as unsigned 32-bit (host_cpu_load_info), which oshi sign-extends past 2^31.
internal fun unsignedTick(raw: Long): Long = if (raw < 0) raw + (1L shl 32) else raw

/**
 * Which oshi and JNA this process actually linked against. Reports a version per visible copy rather than a
 * single path: two copies at one version is benign, two at different versions is the drift that breaks a
 * bundled oshi bound to someone else's JNA.
 */
internal fun describeOshi(): String {
  val oshiClass = SystemInfo::class.java
  // A plugin/module classloader leaves protectionDomain.codeSource null, so the loader's own toString —
  // which names the owning module — is the only reliable identity for the copy that won delegation.
  val definedBy = tryOrNull { oshiClass.classLoader?.toString() } ?: "unknown"
  val loadedFrom = tryOrNull { oshiClass.getResource("SystemInfo.class")?.toString() } ?: "unknown"
  val copies = tryOrNull {
    oshiClass.classLoader?.let { loader ->
      Collections.list(loader.getResources("oshi/SystemInfo.class")).map { url ->
        "${jarVersion(url, "com.github.oshi", "oshi-core") ?: "?"} @ ${jarOf(url)}"
      }
    }
  }.orEmpty()
  return "oshi definedBy=$definedBy loadedFrom=$loadedFrom copies=$copies; jna=${probeJna(oshiClass.classLoader)}"
}

// Reports why the lookup failed, not just that it did: a jar the host does not ship and a module that is
// declared but unreachable from this loader are different problems, and both read as "absent" otherwise.
// initialize=false on purpose — initializing Native links jnidispatch, which is the thing that may be broken.
private fun probeJna(loader: ClassLoader?): String = try {
  val native = Class.forName("com.sun.jna.Native", false, loader)
  val url = native.getResource("Native.class")
  "${url?.let { jarVersion(it, "net.java.dev.jna", "jna") } ?: "?"} @ ${url?.let(::jarOf) ?: "unknown"}"
} catch (t: Throwable) {
  "unavailable ($t)"
}

// jar:file:/path/x.jar!/oshi/SystemInfo.class -> file:/path/x.jar; a class loaded from a directory has no
// jar part, so the whole URL comes back and jarVersion below then finds no coordinates.
private fun jarOf(classUrl: URL): String = classUrl.toString().substringBefore("!/").removePrefix("jar:")

// Reads the coordinates of the jar that provided this very class, so the version cannot come from a
// different copy than the one the URL points at.
private fun jarVersion(classUrl: URL, group: String, artifact: String): String? = tryOrNull {
  URI.create("jar:${jarOf(classUrl)}!/META-INF/maven/$group/$artifact/pom.properties").toURL()
    .openStream().use { stream -> Properties().apply { load(stream) }.getProperty("version") }
}

// Throwable, not Exception: an unloadable native library raises UnsatisfiedLinkError, and a diagnostic must
// never be the reason a probe fails.
private inline fun <T> tryOrNull(block: () -> T): T? =
  try { block() } catch (_: Throwable) { null }
