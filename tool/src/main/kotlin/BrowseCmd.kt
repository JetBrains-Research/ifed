package org.jetbrains.ifed.tool

import com.github.ajalt.mordant.rendering.TextStyles
import com.github.ajalt.mordant.terminal.Terminal
import kotlinx.cli.ArgType
import kotlinx.cli.ExperimentalCli
import kotlinx.cli.Subcommand
import kotlinx.coroutines.runBlocking
import org.jetbrains.ifed.assigner.api.http.FleetFilter
import org.jetbrains.ifed.assigner.client.AssignerFleetClient
import org.jetbrains.ifed.common.std.csvOrNull
import org.jetbrains.ifed.engine.api.common.ExecutionEngineType

@OptIn(ExperimentalCli::class)
class BrowseCmd : Subcommand("browse", "Browse available agents by criteria") {
  private val server by argument(ArgType.String, fullName = "server", description = "IFED server endpoint")
  private val population by option(ArgType.String, fullName = "population", description = "Population (hierarchical)")
  private val version by option(ArgType.String, fullName = "version", description = "Version range spec (e.g. 1.4.*)")
  private val engine by option(ArgType.String, fullName = "engine", description = "Engine: pytorch or kotlin")
  private val engineVersion by option(ArgType.String, fullName = "engine-version", description = "PyTorch bridge id(s), comma-separated (set membership)")
  private val runtimeVersion by option(ArgType.String, fullName = "runtime-version", description = "Agent runtime version range spec (e.g. 2.*)")
  private val gpu by option(ArgType.Boolean, fullName = "gpu", description = "Require GPU")
  private val os by option(ArgType.String, fullName = "os", description = "Operating system (e.g. linux)")
  private val arch by option(ArgType.String, fullName = "arch", description = "Architecture (e.g. x86_64)")

  override fun execute() = runBlocking {
    val assigner = AuthenticatingAssigner(AssignerFleetClient(resolveServer(server)))
    val filter = FleetFilter(
      population = population,
      version = version,
      engine = engine?.let { ExecutionEngineType.valueOf(it.uppercase()) },
      engineVersion = engineVersion?.csvOrNull(),
      runtimeVersion = runtimeVersion,
      gpu = gpu,
      os = os,
      arch = arch,
    )
    val snapshot = assigner.browse(filter)
    // Bold only on a real terminal so piped/redirected output stays plain.
    val bold: (String) -> String =
      if (Terminal().terminalInfo.interactive) { s -> TextStyles.bold(s) } else { s -> s }
    renderFleet(filter, snapshot, bold).forEach(::println)
  }
}
