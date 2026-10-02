package org.jetbrains.ifed.engine.pytorch.agent

import java.util.Properties

internal object NativeCompatibility {
  private val expected = Properties().apply {
    requireNotNull(NativeCompatibility::class.java.getResourceAsStream("/pytorch-native-abi.properties")) {
      "Missing packaged PyTorch native ABI identity"
    }.use { load(it) }
  }

  fun verify(abi: () -> String, torchVersion: () -> String) {
    try {
      check(abi() == expected.getProperty("abi")) {
        "Incompatible IFED native ABI. Install the native libraries bundled with this agent build."
      }
      check(torchVersion() == expected.getProperty("torch")) {
        "Incompatible native PyTorch version. Install the native libraries bundled with this agent build."
      }
    } catch (error: UnsatisfiedLinkError) {
      throw IllegalStateException("IFED native library is missing required ABI exports. Rebuild the native libraries.", error)
    }
  }
}
