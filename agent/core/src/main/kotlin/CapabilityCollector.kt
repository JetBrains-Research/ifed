package org.jetbrains.ifed.agent.core

import org.jetbrains.ifed.common.std.Os
import org.jetbrains.ifed.common.std.Platform
import org.jetbrains.ifed.common.types.HardwareCapabilities
import org.jetbrains.ifed.common.types.SystemCapabilities
import oshi.SystemInfo
import java.net.URI
import java.net.URL
import java.nio.file.Files
import java.nio.file.Path
import java.util.Collections
import java.util.Properties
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

  /**
   * Which native-backed libraries the agent actually linked against. The published fat jar bundles oshi and
   * expects JNA from the host, but an IntelliJ plugin classloader can see a second oshi through
   * `intellij.libraries.oshi.core` — so the copy that wins is delegation-order dependent, not something our
   * build pins. Reported once at startup so a host-side version move is visible in the agent's own log
   * instead of being inferred from a crash.
   *
   * Reports a version per visible copy rather than a single path: two copies at the same version is today's
   * benign state, two at different versions is the drift this exists to catch.
   */
  fun describeNativeProvenance(): String {
    val oshiClass = SystemInfo::class.java
    // IntelliJ's module loaders leave protectionDomain.codeSource null, so the loader's own toString — which
    // names the owning plugin module — is the only reliable identity for the copy that won delegation.
    val definedBy = tryOrNull { oshiClass.classLoader?.toString() } ?: "unknown"
    val loadedFrom = tryOrNull { oshiClass.getResource("SystemInfo.class")?.toString() } ?: "unknown"
    val copies = tryOrNull {
      oshiClass.classLoader?.let { loader ->
        Collections.list(loader.getResources("oshi/SystemInfo.class")).map { url ->
          "${jarVersion(url, "com.github.oshi", "oshi-core") ?: "?"} @ ${jarOf(url)}"
        }
      }
    }.orEmpty()
    // Probed from both loaders: ours answers "can agent code reach JNA", oshi's answers "can the copy that
    // won reach it". A single "absent" conflated the two and pointed at the wrong problem.
    val fromOshi = probeJna(oshiClass.classLoader)
    val fromAgent = probeJna(CapabilityCollector::class.java.classLoader)
    return "oshi definedBy=$definedBy loadedFrom=$loadedFrom copies=$copies; " +
      "jna viaOshiLoader=$fromOshi viaAgentLoader=$fromAgent"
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

// Throwable, not Exception: oshi reads hardware through JNA on Windows and Linux, and an unloadable JNA
// raises UnsatisfiedLinkError — capability detection may degrade, but it must not fail agent creation.
private inline fun <T> tryOrNull(block: () -> T): T? =
  try { block() } catch (_: Throwable) { null }
