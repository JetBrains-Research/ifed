package org.jetbrains.ifed.assigner.service

import org.jetbrains.ifed.assigner.core.AssignerCoreContext
import org.jetbrains.ifed.assigner.core.DependencyConfig
import org.jetbrains.ifed.common.worker.TlsContext

data class AssignerContext(
  val temporalEndpoint: String,
  val port: Int = 0,
  val tls: TlsContext = TlsContext(),
  val coreContext: AssignerCoreContext,
  val dependencies: DependencyConfig,
  val responseWriteTimeoutSeconds: Int = 660,
  val auth: AuthConfig? = null,
)
