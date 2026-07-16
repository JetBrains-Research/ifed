package org.jetbrains.ifed.tool

import kotlinx.cli.ExperimentalCli
import kotlinx.cli.Subcommand
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.Paths

/**
 * `ifed run [run-flags] <script> [script-args]` — a multi-task Python-script supervisor.
 *
 * Exactly one target: `--server <url|alias>`, `--simulate <simulation.yaml>`, or automatic
 * nearest-`simulation.yaml` discovery. The first non-option token is the script; all remaining
 * arguments are forwarded unchanged. The resolved endpoint (never inherited `IFED_SERVER`) is
 * injected into the child, which is owned for its lifetime.
 *
 * Argument parsing and target discovery are pure functions (RunCmdParsing) so they can be unit
 * tested; execution wiring lives in RunSupervisor.
 */
enum class RunTargetMode { SERVER, SIMULATE, DISCOVER }

data class ParsedRunArgs(
  val server: String?,
  val simulate: String?,
  val plain: Boolean,
  val script: String,
  val scriptArgs: List<String>,
) {
  /** The single selected target mode; throws on a missing/conflicting selection. */
  val mode: RunTargetMode
    get() {
      if (server != null && simulate != null) {
        throw IllegalArgumentException("--server and --simulate are mutually exclusive")
      }
      return when {
        server != null -> RunTargetMode.SERVER
        simulate != null -> RunTargetMode.SIMULATE
        else -> RunTargetMode.DISCOVER
      }
    }
}

object RunCmdParsing {
  /**
   * Parse runner flags until the first non-option token, then treat that token as the script and
   * forward every remaining argument unchanged to the script.
   */
  fun parse(args: List<String>): ParsedRunArgs {
    var server: String? = null
    var simulate: String? = null
    var plain = false
    var script: String? = null

    var i = 0
    while (i < args.size) {
      val arg = args[i]
      when {
        arg == "--server" || arg == "-s" -> {
          server = args.getOrNull(++i) ?: throw IllegalArgumentException("--server requires a value")
        }
        arg.startsWith("--server=") -> server = arg.substringAfter("=")
        arg == "--simulate" -> {
          simulate = args.getOrNull(++i) ?: throw IllegalArgumentException("--simulate requires a value")
        }
        arg.startsWith("--simulate=") -> simulate = arg.substringAfter("=")
        arg == "--plain" -> plain = true
        arg.startsWith("-") -> throw IllegalArgumentException("unknown ifed run flag: $arg")
        else -> {
          script = arg
          i++
          break
        }
      }
      i++
    }
    val resolvedScript = script ?: throw IllegalArgumentException("ifed run requires a <script>")
    val scriptArgs = args.drop(i)
    return ParsedRunArgs(server, simulate, plain, resolvedScript, scriptArgs)
  }

  /** Resolve the script-local venv before falling back to `python3` then `python` on PATH. */
  fun resolvePython(script: Path, which: (String) -> Path? = ::whichOnPath): Path {
    val taskPython = script.parent.resolve(".venv/bin/python")
    if (Files.isRegularFile(taskPython) && Files.isExecutable(taskPython)) return taskPython
    for (name in listOf("python3", "python")) {
      which(name)?.let { return it }
    }
    throw IllegalStateException("no python3 or python interpreter found on PATH")
  }

  /**
   * Resolve an explicit path against the caller CWD, requiring a readable regular file and
   * resolving symlinks. Discovery uses the resolved script directory as its anchor.
   */
  fun resolveScript(rawScript: String, cwd: Path): Path {
    val candidate = if (Paths.get(rawScript).isAbsolute) Paths.get(rawScript) else cwd.resolve(rawScript)
    val real = try {
      candidate.toRealPath()
    } catch (e: Exception) {
      throw IllegalArgumentException("script not found: $rawScript")
    }
    if (!Files.isRegularFile(real, LinkOption.NOFOLLOW_LINKS) && !Files.isRegularFile(real)) {
      throw IllegalArgumentException("script is not a regular file: $rawScript")
    }
    if (!Files.isReadable(real)) {
      throw IllegalArgumentException("script is not readable: $rawScript")
    }
    return real
  }

  /**
   * Discover the nearest `simulation.yaml` searching upward from `startDir` to the enclosing `.git`
   * repository root (or the filesystem root if none). Crossing mount points is allowed. Returns
   * null if none is found.
   */
  fun discoverSimulationYaml(startDir: Path): Path? {
    var dir: Path? = startDir.toAbsolutePath().normalize()
    while (dir != null) {
      val candidate = dir.resolve("simulation.yaml")
      if (Files.isRegularFile(candidate)) return candidate.toRealPath()
      if (Files.isDirectory(dir.resolve(".git"))) return null // repo root reached, none found
      dir = dir.parent
    }
    return null
  }

  private fun whichOnPath(name: String): Path? {
    val path = System.getenv("PATH") ?: return null
    for (entry in path.split(java.io.File.pathSeparator)) {
      if (entry.isEmpty()) continue
      val candidate = Paths.get(entry, name)
      if (Files.isExecutable(candidate) && Files.isRegularFile(candidate)) return candidate
    }
    return null
  }
}

/** Help-surface entry; execution is custom-dispatched before kotlinx.cli parses subcommands. */
@OptIn(ExperimentalCli::class)
class RunCliCmd : Subcommand("run", "Run and supervise a Python script") {
  override fun execute() {}
}

/** `ifed run` command entry point. Returns the process exit code. */
object RunCmd {
  fun execute(args: List<String>): Int {
    if (args.isEmpty() || args == listOf("--help") || args == listOf("-h")) {
      println("Usage: ifed run [--server <url> | --simulate <simulation.yaml>] [--plain] <script> [script-args]")
      return 0
    }
    val parsed = RunCmdParsing.parse(args)
    val cwd = Paths.get("").toAbsolutePath()
    val script = RunCmdParsing.resolveScript(parsed.script, cwd)
    val python = RunCmdParsing.resolvePython(script)

    val target = when (parsed.mode) {
      RunTargetMode.SERVER -> RunTarget.server(parsed.server!!)
      RunTargetMode.SIMULATE -> {
        val yaml = cwd.resolve(parsed.simulate!!).toRealPath()
        RunTarget.simulate(yaml)
      }
      RunTargetMode.DISCOVER -> {
        val yaml = RunCmdParsing.discoverSimulationYaml(script.parent)
          ?: throw IllegalArgumentException(
            "no target: pass --server <url>, --simulate <simulation.yaml>, or place a " +
              "simulation.yaml at or above ${script.parent}"
          )
        RunTarget.simulate(yaml)
      }
    }

    val reporting = RunReportingServer()
    val modeLabel = if (parsed.mode == RunTargetMode.SERVER) "server" else "simulate"
    val screen = RunScreen(parsed.plain, RunHeader(modeLabel, target.endpoint, script.fileName.toString()))
    val supervisor = RunSupervisor(target, python, script, parsed.scriptArgs, reporting, screen)

    val signal = sun.misc.Signal("INT")
    val previous = sun.misc.Signal.handle(signal) { supervisor.interrupt() }
    return try {
      supervisor.run()
    } finally {
      try { reporting.close() } catch (e: Exception) { /* ignore */ }
      if (!target.ownsSimulation) target.close()
      sun.misc.Signal.handle(signal, previous)
    }
  }
}
