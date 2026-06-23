package org.jetbrains.ifed.tool

import com.github.ajalt.mordant.terminal.Terminal
import com.github.ajalt.mordant.widgets.Panel
import kotlinx.cli.ArgType
import kotlinx.cli.ExperimentalCli
import kotlinx.cli.default
import kotlinx.coroutines.runBlocking
import org.jetbrains.ifed.assigner.api.http.FleetFilter
import org.jetbrains.ifed.engine.api.common.ExecutionEngineType

@OptIn(ExperimentalCli::class)
class BrowseCmd : BaseCommand("browse", "Browse available agents by criteria") {
  private val population by option(ArgType.String, fullName = "population", description = "Population (hierarchical)")
  private val version by option(ArgType.String, fullName = "version", description = "Version range spec (e.g. 1.4.*)")
  private val engine by option(ArgType.String, fullName = "engine", description = "Engine: pytorch or kotlin")
  private val gpu by option(ArgType.Boolean, fullName = "gpu", description = "Require GPU")
  private val os by option(ArgType.String, fullName = "os", description = "Operating system (e.g. linux)")
  private val arch by option(ArgType.String, fullName = "arch", description = "Architecture (e.g. x86_64)")
  private val plain by option(ArgType.Boolean, fullName = "plain", description = "plain (non-TUI) output").default(false)

  override fun execute() = runBlocking {
    val filter = FleetFilter(
      population = population,
      version = version,
      engine = engine?.let { ExecutionEngineType.valueOf(it.uppercase()) },
      gpu = gpu,
      os = os,
      arch = arch,
    )
    val snapshot = assigner.browse(filter)
    val lines = renderFleet(filter, snapshot)

    val terminal = Terminal()
    if (!plain && terminal.terminalInfo.interactive) {
      val body = lines.drop(1).joinToString("\n")
      terminal.println(Panel(body, title = lines.first(), expand = false))
    } else {
      lines.forEach(::println)
    }
  }
}
