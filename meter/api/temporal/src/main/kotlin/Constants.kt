package org.jetbrains.ifed.meter.api.temporal

class Constants {
  companion object {
    const val METER_TASK_QUEUE = "meter"
    const val MAX_BUNDLE_BYTES = 32L * 1024 * 1024
    const val MAX_METRIC_KEYS = 10_000
    const val MAX_KEY_LEN = 256
    const val MAX_HISTOGRAM_ELEMENTS = 1_000_000L
  }
}
