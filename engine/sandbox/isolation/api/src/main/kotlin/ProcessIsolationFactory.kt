package org.jetbrains.ifed.engine.sandbox.isolation.api

interface ProcessIsolationFactory : AutoCloseable {
  fun create(workerId: String): ProcessIsolation
  override fun close() {}
}
