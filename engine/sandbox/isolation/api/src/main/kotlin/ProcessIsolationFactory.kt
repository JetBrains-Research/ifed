package org.jetbrains.ifed.engine.sandbox.isolation.api

interface ProcessIsolationFactory {
  fun create(workerId: String): ProcessIsolation
}
