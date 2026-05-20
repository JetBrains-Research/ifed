package org.jetbrains.ifed.tool

val SERVER_ALIASES = mapOf(
  "stgn" to "https://stgn.ifed.jbf.app",
  "prod" to "https://ifed.jbf.app",
)

fun resolveServer(server: String): String = SERVER_ALIASES[server] ?: server

fun resolveAlias(server: String): String =
  SERVER_ALIASES.entries.firstOrNull { it.value == server }?.key ?: server
