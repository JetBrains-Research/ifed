package org.jetbrains.ifed.engine.sandbox.isolation.api

interface ProcessIsolation : AutoCloseable {
  fun setup()
  fun wrapCommand(jvmArgs: List<String>): List<String>
}
