package org.jetbrains.ifed.meter.core

interface MeterBridge {
  fun push(contextJson: String)
  fun finish(contextJson: String)
}
