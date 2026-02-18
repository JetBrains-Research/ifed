package org.jetbrains.ifed.engine.sandbox.isolation.api

interface ProcessIsolation : AutoCloseable {
  fun setup()
  fun javaCommand(args: List<String>): List<String>
}
