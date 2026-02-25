package org.jetbrains.ifed.engine.sandbox.common

enum class OsPlatform {
  MAC_OS,
  LINUX,
  UNKNOWN;

  companion object {
    val current: OsPlatform by lazy {
      val osName = System.getProperty("os.name").lowercase()
      when {
        osName.contains("mac") || osName.contains("darwin") -> MAC_OS
        osName.contains("linux") -> LINUX
        else -> UNKNOWN
      }
    }
  }
}
