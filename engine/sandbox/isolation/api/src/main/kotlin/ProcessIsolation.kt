package org.jetbrains.ifed.engine.sandbox.isolation.api

interface ProcessIsolation : AutoCloseable {
  fun oomKillCount(): Long? = null
  fun setup()
  fun java(args: List<String>): List<String>
}
