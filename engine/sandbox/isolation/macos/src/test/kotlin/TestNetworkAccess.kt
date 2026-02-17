package org.jetbrains.ifed.engine.sandbox.isolation.macos

import java.net.Socket

object TestNetworkAccess {
  @JvmStatic
  fun main(args: Array<String>) {
    try {
      Socket("1.1.1.1", 80).use { }
      println("NETWORK_ALLOWED")
    } catch (e: Exception) {
      println("NETWORK_BLOCKED: ${e.javaClass.simpleName}")
    }
  }
}
