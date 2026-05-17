package org.jetbrains.ifed.engine.pytorch.server

data class PipInstallPolicy(
  val indexUrl: String,
  val extraAllowedHosts: List<String>,
  val timeoutSecs: Long,
)
