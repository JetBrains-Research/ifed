package org.jetbrains.ifed.tool

import kotlinx.cli.ArgType
import kotlinx.cli.ExperimentalCli
import kotlinx.cli.Subcommand
import org.jetbrains.ifed.driver.api.http.DriverApi
import org.jetbrains.ifed.driver.client.DriverClient

@OptIn(ExperimentalCli::class)
abstract class BaseCommand(name: String, description: String) : Subcommand(name, description) {
  private val serverEndpoint by option(
    ArgType.String,
    fullName = "server",
    shortName = "s",
    description = "IFED server endpoint"
  )

  protected val endpoint: String by lazy {
    resolveServer(requireNotNull(serverEndpoint) { "Server endpoint is required (--server)" })
  }

  val driver: DriverApi by lazy {
    AuthenticatingDriver(DriverClient(endpoint))
  }
}
