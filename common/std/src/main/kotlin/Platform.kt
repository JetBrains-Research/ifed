package org.jetbrains.ifed.common.std

enum class Os { MAC_OS, LINUX, UNKNOWN }

enum class Arch { X86_64, AARCH64, UNKNOWN }

enum class NativePlatform(val id: String, val libExt: String) {
  // todo: need to detect glibc/musl for linux
  OSX_AARCH64("osx-aarch64", "dylib"),
  LINUX_X86_64("linux-x86_64", "so"),
  LINUX_AARCH64("linux-aarch64", "so");
}

object Platform {
  val os: Os by lazy {
    val name = System.getProperty("os.name")?.lowercase() ?: ""
    when {
      name.contains("mac") || name.contains("darwin") -> Os.MAC_OS
      name.contains("linux") -> Os.LINUX
      else -> Os.UNKNOWN
    }
  }

  val arch: Arch by lazy {
    when (System.getProperty("os.arch") ?: "") {
      "aarch64", "arm64" -> Arch.AARCH64
      "amd64", "x86_64" -> Arch.X86_64
      else -> Arch.UNKNOWN
    }
  }

  val native: NativePlatform? by lazy {
    when (os) {
      Os.MAC_OS -> when (arch) {
        Arch.AARCH64 -> NativePlatform.OSX_AARCH64
        else -> null
      }

      Os.LINUX -> when (arch) {
        Arch.X86_64 -> NativePlatform.LINUX_X86_64
        Arch.AARCH64 -> NativePlatform.LINUX_AARCH64
        else -> null
      }

      else -> null
    }
  }
}
