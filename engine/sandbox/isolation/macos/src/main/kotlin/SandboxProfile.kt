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

  fun generate(config: IsolationConfig): String {
    val readRules = config.readablePaths.joinToString("\n") { path ->
      "(allow file-read* (subpath \"${resolvePath(path)}\"))"
    }
    val writeRules = config.writablePaths.joinToString("\n") { path ->
      "(allow file-read* file-write* (subpath \"${resolvePath(path)}\"))"
    }
    val execRules = config.executablePaths.joinToString("\n") { path ->
      "(allow process-exec (literal \"${resolvePath(path)}\"))"
    }
    return template
      .replace("{{readRules}}", readRules)
      .replace("{{writeRules}}", writeRules)
      .replace("{{execRules}}", execRules)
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
