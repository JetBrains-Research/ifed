package org.jetbrains.ifed.tool

object Completions {
  fun run(args: List<String>) {
    val completions = ShellCompletions()
    var shellArg: String? = null
    var print = false
    val iter = args.iterator()
    while (iter.hasNext()) {
      when (val arg = iter.next()) {
        "--shell" -> shellArg = if (iter.hasNext()) iter.next() else error("--shell requires a value")
        "--print" -> print = true
        "--help" -> {
          println("Usage: ifed completions [--shell bash|zsh|fish] [--print]")
          println("  --shell  Shell type (default: auto-detect)")
          println("  --print  Print completion script to stdout instead of installing")
          return
        }
        else -> error("Unknown argument: $arg")
      }
    }

    val target = shellArg?.let {
      ShellCompletions.Shell.entries.firstOrNull { s -> s.name.equals(it, ignoreCase = true) }
        ?: error("Unknown shell: $it. Supported: bash, zsh, fish")
    }

    if (print) {
      completions.print(target ?: completions.detect() ?: error("Cannot detect shell. Use --shell"))
    } else {
      println(completions.install(target))
    }
  }
}
