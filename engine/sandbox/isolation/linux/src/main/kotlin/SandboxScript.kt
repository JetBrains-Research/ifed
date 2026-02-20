package org.jetbrains.ifed.engine.sandbox.isolation.linux

import org.jetbrains.ifed.engine.sandbox.isolation.api.IsolationConfig
import java.nio.file.Files
import java.nio.file.Path

object SandboxScript {
  private val template: String by lazy {
    SandboxScript::class.java.getResourceAsStream("/sandbox.sh.template")
      ?.bufferedReader()?.readText()
      ?: error("sandbox.sh.template not found on classpath")
  }

  fun generate(config: IsolationConfig, rootDir: Path, javaPath: Path): String {
    val newRoot = rootDir.toAbsolutePath().toString()
    val java = javaPath.toAbsolutePath().toString()
    val readPaths = config.readablePaths.map { it.toAbsolutePath().normalize() }
    val writePaths = config.writablePaths.map { it.toAbsolutePath().normalize() }
    val dedupedRead = deduplicatePaths(readPaths)
    val dedupedWrite = deduplicatePaths(writePaths)
    // Remove readable paths already covered by a writable parent
    val effectiveRead = dedupedRead.filter { rp -> dedupedWrite.none { wp -> rp.startsWith(wp) } }

    val allPaths = effectiveRead + dedupedWrite
    val mountPoints = allPaths.joinToString("\n") { path ->
      val mountPoint = "$newRoot$path"
      if (Files.isRegularFile(path)) {
        "mkdir -p \"${Path.of(mountPoint).parent}\"\ntouch \"$mountPoint\""
      } else {
        "mkdir -p \"$mountPoint\""
      }
    }

    val roMounts = effectiveRead.joinToString("\n") { path ->
      "mount --bind \"$path\" \"$newRoot$path\"\nmount -o remount,ro,bind \"$newRoot$path\""
    }

    val rwMounts = dedupedWrite.joinToString("\n") { path ->
      "mount --bind \"$path\" \"$newRoot$path\""
    }

    return template
      .replace("{{NEWROOT}}", newRoot)
      .replace("{{JAVA_PATH}}", java)
      .replace("{{MOUNT_POINTS}}", mountPoints)
      .replace("{{RO_MOUNTS}}", roMounts)
      .replace("{{RW_MOUNTS}}", rwMounts)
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
