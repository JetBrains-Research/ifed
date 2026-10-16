package org.jetbrains.ifed.tool

import kotlinx.cli.ArgType
import kotlinx.cli.ExperimentalCli
import kotlinx.cli.Subcommand
import kotlinx.cli.default
import org.jetbrains.ifed.assigner.api.http.AssignerFleetApi
import org.jetbrains.ifed.assigner.client.AssignerFleetClient
import org.jetbrains.ifed.driver.api.http.DriverApi
import org.jetbrains.ifed.driver.client.DriverClient

@OptIn(ExperimentalCli::class)
abstract class BaseCommand(name: String, description: String) : Subcommand(name, description) {
  private val serverEndpoint by option(
    ArgType.String,
    fullName = "server",
    shortName = "s",
    description = serverOptionHelp()
  ).default(DEFAULT_SERVER)

  protected val target: ServerTarget by lazy { resolveServer(serverEndpoint) }

  val driver: DriverApi by lazy {
    AuthenticatingDriver(DriverClient(target.driver), target.driver)
  }

  val assigner: AssignerFleetApi by lazy {
    AuthenticatingAssigner(AssignerFleetClient(target.assigner), target.assigner)
  }
}
