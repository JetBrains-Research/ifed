package org.jetbrains.ifed.engine.sandbox.isolation.factory

import org.jetbrains.ifed.engine.sandbox.isolation.api.ProcessIsolation
import org.jetbrains.ifed.engine.sandbox.isolation.api.ProcessIsolationFactory

object NoProcessIsolation : ProcessIsolation {
  override fun setup() {}
  override fun wrapCommand(jvmArgs: List<String>) = jvmArgs
  override fun close() {}
}

object NoProcessIsolationFactory : ProcessIsolationFactory {
  override fun create(workerId: String): ProcessIsolation = NoProcessIsolation
}
