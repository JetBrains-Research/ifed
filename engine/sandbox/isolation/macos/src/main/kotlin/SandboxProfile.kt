package org.jetbrains.ifed.engine.sandbox.isolation.macos

import java.nio.file.Path
import kotlin.io.path.absolute
import kotlin.io.path.exists

object SandboxProfile {
  private val template: String by lazy {
    SandboxProfile::class.java.getResourceAsStream("/sandbox-profile.sb.template")
      ?.bufferedReader()?.readText()
      ?: error("sandbox-profile.sb.template not found on classpath")
  }

  fun generate(javaHome: Path, outputDir: Path, socketDir: Path, readablePaths: List<Path>): String {
    val javaPath = javaHome.resolve("bin/java")
    val tempDir = Path.of(System.getProperty("java.io.tmpdir"))
    val readRules = readablePaths.joinToString("\n") { path ->
      "(allow file-read* (subpath \"${resolvePath(path)}\"))"
    }
    return template
      .replace("{{javaHome}}", resolvePath(javaHome))
      .replace("{{tempDir}}", resolvePath(tempDir.parent))
      .replace("{{readRules}}", readRules)
      .replace("{{outputDir}}", resolvePath(outputDir))
      .replace("{{socketDir}}", resolvePath(socketDir))
      .replace("{{javaPath}}", resolvePath(javaPath))
  }

  internal fun resolvePath(path: Path): String {
    var current = path.absolute().normalize()
    val missing = mutableListOf<String>()
    while (!current.exists()) {
      missing.add(current.fileName.toString())
      current = current.parent ?: break
    }
    val resolved = current.toRealPath().resolve(missing.asReversed().fold(Path.of("")) { acc, s -> acc.resolve(s) })
    return resolved.toString().replace("\\", "\\\\").replace("\"", "\\\"")
  }
}
