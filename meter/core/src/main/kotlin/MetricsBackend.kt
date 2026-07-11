package org.jetbrains.ifed.meter.core

import java.nio.file.Path

interface MetricsBackend {
  fun push(project: String, runName: String, step: Long, slot: String, bundle: Path)
  fun finish(project: String, runName: String)
}
