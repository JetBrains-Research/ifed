package org.jetbrains.ifed.engine.sandbox.isolation.linux

import org.jetbrains.ifed.engine.sandbox.isolation.api.IsolationConfig
import java.nio.file.Files
import java.nio.file.Path

object SandboxScript {
  private val PLACEHOLDER_REGEX = Regex("\\{\\{(\\w+)\\}\\}")

  private val template: String by lazy {
    SandboxScript::class.java.getResourceAsStream("/sandbox.sh.template")
      ?.bufferedReader()?.readText()
      ?: error("sandbox.sh.template not found on classpath")
  }

  /** Escapes a string for safe interpolation inside double-quoted shell contexts. */
  private fun escapeForShell(s: String): String {
    require(!s.any { it.isISOControl() }) { "Path contains control characters: $s" }
    return s.replace("\\", "\\\\")
      .replace("\"", "\\\"")
      .replace("`", "\\`")
      .replace("\$", "\\$")
  }

  /** NVIDIA device nodes required for GPU access inside the sandbox. */
  private val NVIDIA_DEVICES = listOf(
    "/dev/nvidia0",
    "/dev/nvidiactl",
    "/dev/nvidia-uvm",
    "/dev/nvidia-uvm-tools",
  )

  /** Host paths containing NVIDIA driver libraries. */
  private val NVIDIA_LIB_PATHS = listOf(
    Path.of("/usr/lib/x86_64-linux-gnu"),
    Path.of("/usr/lib64"),
  )

  fun generate(
    config: IsolationConfig,
    rootDir: Path,
    javaPath: Path,
    seccompExec: Path,
    executableWritePaths: Set<Path> = emptySet(),
    cgroupPath: String? = null,
  ): String {
    val newRoot = escapeForShell(rootDir.toAbsolutePath().toString())
    val java = escapeForShell(javaPath.toAbsolutePath().toString())
    val allReadable = config.readablePaths + config.executablePaths
    val readPaths = allReadable.map { it.toAbsolutePath().normalize() }
    val writePaths = config.writablePaths.map { it.toAbsolutePath().normalize() }
    val dedupedRead = deduplicatePaths(readPaths)
    val dedupedWrite = deduplicatePaths(writePaths)
    // Remove readable paths already covered by a writable parent
    val effectiveRead = dedupedRead.filter { rp -> dedupedWrite.none { wp -> rp.startsWith(wp) } }
    val normalizedExecWrite = executableWritePaths.map { it.toAbsolutePath().normalize() }.toSet()

    val allPaths = effectiveRead + dedupedWrite
    val mountPoints = allPaths.joinToString("\n") { path ->
      val escapedPath = escapeForShell(path.toString())
      val mountPoint = "$newRoot$escapedPath"
      if (Files.isRegularFile(path)) {
        val escapedParent = "$newRoot${escapeForShell(path.parent.toString())}"
        "mkdir -p \"$escapedParent\"\ntouch \"$mountPoint\""
      } else {
        "mkdir -p \"$mountPoint\""
      }
    }

    val roMounts = effectiveRead.joinToString("\n") { path ->
      val escapedPath = escapeForShell(path.toString())
      "mount --bind \"$escapedPath\" \"$newRoot$escapedPath\"\nmount -o remount,ro,bind \"$newRoot$escapedPath\""
    }

    val rwMounts = dedupedWrite.joinToString("\n") { path ->
      val escapedPath = escapeForShell(path.toString())
      val needsExec = normalizedExecWrite.any { path.startsWith(it) }
      val options = if (needsExec) "nosuid,nodev" else "nosuid,nodev,noexec"
      "mount --bind \"$escapedPath\" \"$newRoot$escapedPath\"\nmount -o remount,bind,$options \"$newRoot$escapedPath\""
    }

    val seccomp = escapeForShell(seccompExec.toAbsolutePath().toString())

    val cgroup = cgroupPath?.let { escapeForShell(it) } ?: ""

    val gpuMounts = if (config.gpuEnabled) generateGpuMounts(newRoot) else ""

    val replacements = mapOf(
      "NEWROOT" to newRoot,
      "JAVA_PATH" to java,
      "SECCOMP_EXEC" to seccomp,
      "CGROUP_PATH" to cgroup,
      "MOUNT_POINTS" to mountPoints,
      "RO_MOUNTS" to roMounts,
      "RW_MOUNTS" to rwMounts,
      "GPU_MOUNTS" to gpuMounts,
    )
    return PLACEHOLDER_REGEX.replace(template) { match ->
      replacements[match.groupValues[1]] ?: error("Unknown placeholder: ${match.value}")
    }
  }

  private fun generateGpuMounts(newRoot: String): String {
    val lines = mutableListOf<String>()
    // Bind-mount NVIDIA device nodes into the sandbox /dev
    for (dev in NVIDIA_DEVICES) {
      val escaped = escapeForShell(dev)
      lines += "if [ -e \"$escaped\" ]; then"
      lines += "  touch \"$newRoot$escaped\""
      lines += "  mount --bind \"$escaped\" \"$newRoot$escaped\""
      lines += "fi"
    }
    // Bind-mount NVIDIA driver libraries (read-only)
    for (libPath in NVIDIA_LIB_PATHS) {
      val escaped = escapeForShell(libPath.toString())
      lines += "if [ -d \"$escaped\" ]; then"
      lines += "  mkdir -p \"$newRoot$escaped\""
      lines += "  mount --bind \"$escaped\" \"$newRoot$escaped\""
      lines += "  mount -o remount,ro,bind \"$newRoot$escaped\""
      lines += "fi"
    }
    return lines.joinToString("\n")
  }

  internal fun deduplicatePaths(paths: List<Path>): List<Path> {
    val sorted = paths.sortedBy { it.nameCount }
    val result = mutableListOf<Path>()
    for (path in sorted) {
      if (result.none { parent -> path.startsWith(parent) }) {
        result.add(path)
      }
    }
    return result
  }
}
