package org.jetbrains.ifed.engine.sandbox.isolation.factory

import org.jetbrains.ifed.engine.sandbox.common.WorkerPaths
import org.jetbrains.ifed.engine.sandbox.isolation.api.ProcessIsolationFactory
import org.jetbrains.ifed.engine.sandbox.isolation.macos.MacOsProcessIsolationFactory

fun createProcessIsolationFactory(config: IsolationConfig?, paths: WorkerPaths): ProcessIsolationFactory {
  if (config == null) return NoProcessIsolationFactory
  if (!isMacOs()) return NoProcessIsolationFactory
  return MacOsProcessIsolationFactory(config.memoryLimit, config.cpuLimit, config.readablePaths, paths)
}

private fun isMacOs(): Boolean {
  val osName = System.getProperty("os.name").lowercase()
  return osName.contains("mac") || osName.contains("darwin")
}
