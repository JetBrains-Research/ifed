package org.jetbrains.ifed.tool

import com.github.ajalt.mordant.rendering.TextStyles
import com.github.ajalt.mordant.terminal.Terminal
import kotlinx.cli.ArgType
import kotlinx.cli.ExperimentalCli
import kotlinx.cli.Subcommand
import kotlinx.cli.default
import kotlinx.cli.multiple
import kotlinx.coroutines.runBlocking
import org.jetbrains.ifed.assigner.api.http.FleetFilter
import org.jetbrains.ifed.assigner.client.AssignerFleetClient
import org.jetbrains.ifed.common.std.csvOrNull
import org.jetbrains.ifed.engine.api.common.ExecutionEngineType

@OptIn(ExperimentalCli::class)
class BrowseCmd : Subcommand("browse", "Browse available agents and datasets by criteria") {
  private val server by option(
    ArgType.String,
    fullName = "server",
    shortName = "s",
    description = serverOptionHelp(),
  ).default(DEFAULT_SERVER)
  private val population by option(ArgType.String, fullName = "population", description = "Population (hierarchical)")
  private val version by option(ArgType.String, fullName = "version", description = "Version range spec (e.g. 1.4.*)")
  private val engine by option(ArgType.String, fullName = "engine", description = "Engine: pytorch | kotlin; filter by pytorch agent-abi version range as pytorch:<range> (e.g. pytorch:2.*), comma-separate for a set")
  private val runtimeVersion by option(ArgType.String, fullName = "runtime-version", description = "Agent runtime version range spec (e.g. 2.*)")
  private val gpu by option(ArgType.Boolean, fullName = "gpu", description = "Require GPU")
  private val os by option(ArgType.String, fullName = "os", description = "Operating system (e.g. linux)")
  private val arch by option(ArgType.String, fullName = "arch", description = "Architecture (e.g. x86_64)")
  private val datasets by option(
    ArgType.String,
    fullName = "dataset",
    description = "Only agents holding this dataset: Name[:version]. Repeatable; all must be held",
  ).multiple()
  private val describe by option(
    ArgType.String,
    fullName = "describe",
    description = "Also print schemas (all datasets unless --dataset narrows): ${DescribeFormat.values}; bare --describe means ${DescribeFormat.DEFAULT.name.lowercase()}",
  )

  override fun execute() = runBlocking {
    // --engine accepts `type` or `type:<abi-range>` tokens (e.g. pytorch:2.*); an agent matches any of them.
    val engineTokens = engine?.csvOrNull()
    val engineType = engineTokens?.map { it.substringBefore(":") }?.distinct()?.let { types ->
      require(types.size == 1) { "--engine must use a single engine type, got: ${types.joinToString(",")}" }
      ExecutionEngineType.valueOf(types.single().uppercase())
    }
    val engineVersions = engineTokens?.mapNotNull { it.substringAfter(":", "").ifBlank { null } }?.takeIf { it.isNotEmpty() }
    require(engineVersions == null || engineType == ExecutionEngineType.PYTORCH) { "an agent-abi version range (pytorch:<range>) is only valid with engine pytorch" }
    val format = describe?.let {
      DescribeFormat.parse(it) ?: error("Invalid --describe value '$it'. Valid values: ${DescribeFormat.values}")
    }
    val serverUrl = resolveServer(server).assigner
    val assigner = AuthenticatingAssigner(AssignerFleetClient(serverUrl), serverUrl)
    val filter = FleetFilter(
      population = population,
      version = version,
      engine = engineType,
      engineVersion = engineVersions,
      runtimeVersion = runtimeVersion,
      gpu = gpu,
      os = os,
      arch = arch,
      datasets = datasets.ifEmpty { null },
      // No selector means describe whatever the fleet has, rather than nothing.
      describeAll = format != null && datasets.isEmpty(),
    )
    val snapshot = assigner.browse(filter)
    // Bold only on a real terminal so piped/redirected output stays plain.
    val bold: (String) -> String =
      if (Terminal().terminalInfo.interactive) { s -> TextStyles.bold(s) } else { s -> s }

    val lines = renderFleet(filter, snapshot, bold) +
      if (format == null) emptyList() else renderDescribeSections(datasets, format, snapshot, bold)
    lines.forEach(::println)
  }
}

enum class DescribeFormat {
  PLAIN, KOTLIN, PYTORCH;

  companion object {
    val DEFAULT = PLAIN

    fun parse(value: String): DescribeFormat? = entries.firstOrNull { it.name.equals(value, ignoreCase = true) }
    val values: String get() = entries.joinToString(" | ") { it.name.lowercase() }
  }
}

/**
 * Expands a bare `--describe` to `--describe plain`. kotlinx-cli has no optional-value options, so
 * the default is applied to the argument list before parsing rather than by the option itself.
 */
fun withDescribeDefault(args: Array<String>): Array<String> {
  if (args.firstOrNull() != "browse") return args
  val out = mutableListOf<String>()
  args.forEachIndexed { i, arg ->
    out += arg
    if (arg == "--describe") {
      val next = args.getOrNull(i + 1)
      if (next == null || next.startsWith("-")) out += DescribeFormat.DEFAULT.name.lowercase()
    }
  }
  return out.toTypedArray()
}
