package org.jetbrains.ifed.engine.sandbox.common

import org.jetbrains.ifed.common.std.Os
import org.jetbrains.ifed.common.std.Platform

enum class OsPlatform {
  MAC_OS,
  LINUX,
  UNKNOWN;

  companion object {
    val current: OsPlatform by lazy {
      when (Platform.os) {
        Os.MAC_OS -> MAC_OS
        Os.LINUX -> LINUX
        Os.UNKNOWN -> UNKNOWN
      }
    }
  }
}
