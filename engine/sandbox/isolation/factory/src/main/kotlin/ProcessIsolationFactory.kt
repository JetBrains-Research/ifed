package org.jetbrains.ifed.engine.sandbox.isolation.factory

import org.jetbrains.ifed.engine.sandbox.common.OsPlatform
import org.jetbrains.ifed.engine.sandbox.isolation.api.IsolationConfig
import org.jetbrains.ifed.engine.sandbox.isolation.api.ProcessIsolationFactory
import org.jetbrains.ifed.engine.sandbox.isolation.linux.LinuxProcessIsolationFactory
import org.jetbrains.ifed.engine.sandbox.isolation.macos.MacOsProcessIsolationFactory

fun createProcessIsolationFactory(config: IsolationConfig): ProcessIsolationFactory {
  return when (OsPlatform.current) {
    OsPlatform.MAC_OS -> MacOsProcessIsolationFactory(config)
    OsPlatform.LINUX -> LinuxProcessIsolationFactory(config)
  }
}
