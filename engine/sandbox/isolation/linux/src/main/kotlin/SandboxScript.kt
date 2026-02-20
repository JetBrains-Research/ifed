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

  fun generate(
    config: IsolationConfig,
    rootDir: Path,
    javaPath: Path,
    seccompExec: Path? = null,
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

    val seccomp = seccompExec?.let { escapeForShell(it.toAbsolutePath().toString()) } ?: ""

    val cgroup = cgroupPath?.let { escapeForShell(it) } ?: ""

    val replacements = mapOf(
      "NEWROOT" to newRoot,
      "JAVA_PATH" to java,
      "SECCOMP_EXEC" to seccomp,
      "CGROUP_PATH" to cgroup,
      "MOUNT_POINTS" to mountPoints,
      "RO_MOUNTS" to roMounts,
      "RW_MOUNTS" to rwMounts,
    )
    return PLACEHOLDER_REGEX.replace(template) { match ->
      replacements[match.groupValues[1]] ?: error("Unknown placeholder: ${match.value}")
    }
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
