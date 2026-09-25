package org.jetbrains.ifed.tool

import kotlinx.cli.ExperimentalCli
import kotlinx.cli.Subcommand
import kotlinx.coroutines.runBlocking

@OptIn(ExperimentalCli::class)
class LoginCmd : Subcommand("login", "Sign in with Google and save credentials for the CLI and Python SDK") {
  override fun execute() {
    runBlocking { Authenticator.forceReauthenticate() }
    println("Credentials saved to ~/.ifed/credentials.json. The CLI and Python SDK will refresh them automatically.")
  }
}
