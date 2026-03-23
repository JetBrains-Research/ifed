package org.jetbrains.ifed.engine.sandbox.isolation.macos

import org.jetbrains.ifed.engine.sandbox.isolation.api.IsolationConfig
import java.nio.file.Path
import kotlin.io.path.absolute
import kotlin.io.path.exists

object SandboxProfile {
  private val template: String by lazy {
    SandboxProfile::class.java.getResourceAsStream("/sandbox-profile.sb.template")
      ?.bufferedReader()?.readText()
      ?: error("sandbox-profile.sb.template not found on classpath")
  }

  private fun resolveAll(path: Path): List<String> {
    val sym = resolvePath(path)
    val real = resolveRealPath(path)
    return if (sym == real) listOf(sym) else listOf(sym, real)
  }

  fun generate(config: IsolationConfig): String {
    val readRules = config.readablePaths.flatMap(::resolveAll)
      .distinct().joinToString("\n") { "(allow file-read* (subpath \"$it\"))" }
    val writeRules = config.writablePaths.flatMap(::resolveAll)
      .distinct().joinToString("\n") { "(allow file-read* file-write* (subpath \"$it\"))" }
    val execRules = config.executablePaths.flatMap(::resolveAll)
      .distinct().joinToString("\n") { "(allow process-exec (literal \"$it\"))" }
    return template
      .replace("{{readRules}}", readRules)
      .replace("{{writeRules}}", writeRules)
      .replace("{{execRules}}", execRules)
  }

  internal fun resolvePath(path: Path): String =
    path.absolute().normalize().toString().replace("\\", "\\\\").replace("\"", "\\\"")

  internal fun resolveRealPath(path: Path): String {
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
