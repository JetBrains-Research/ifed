package org.jetbrains.ifed.tool

import kotlinx.cli.ArgType
import kotlinx.cli.ExperimentalCli
import kotlinx.cli.Subcommand
import kotlinx.coroutines.runBlocking
import org.jetbrains.ifed.driver.client.DriverClient

@OptIn(ExperimentalCli::class)
abstract class BaseCommand(name: String, description: String) : Subcommand(name, description) {
  private val driverEndpoint by option(
    ArgType.String,
    fullName = "driver",
    description = "Driver service endpoint"
  )

  protected val endpoint: String by lazy {
    requireNotNull(driverEndpoint) { "Driver endpoint is required (--driver)" }
  }

  val driver by lazy {
    DriverClient(endpoint)
  }

  protected fun ensureAuthenticated(): Credentials? = runBlocking {
    Authenticator.ensureAuthenticated(endpoint)
  }
}
