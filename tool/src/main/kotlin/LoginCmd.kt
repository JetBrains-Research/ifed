package org.jetbrains.ifed.tool

import kotlinx.cli.ExperimentalCli
import kotlinx.cli.Subcommand
import kotlinx.cli.ArgType
import kotlinx.cli.default
import kotlinx.coroutines.runBlocking

@OptIn(ExperimentalCli::class)
class LoginCmd : Subcommand("login", "Sign in with Google and save credentials for the CLI and Python SDK") {
  private val server by option(
    ArgType.String,
    fullName = "server",
    shortName = "s",
    description = serverOptionHelp(),
  )

  override fun execute() {
    val serverUrl = resolveServer(selectedServer(server)).driver
    runBlocking { Authenticator.forceReauthenticate(serverUrl) }
    println("Credentials saved for $serverUrl. The CLI and Python SDK will refresh them automatically.")
  }
}
