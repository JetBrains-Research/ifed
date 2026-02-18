package org.jetbrains.ifed.engine.sandbox.isolation.api

interface ProcessIsolation : AutoCloseable {
  fun setup()
  fun wrapCommand(args: List<String>): List<String>
}
