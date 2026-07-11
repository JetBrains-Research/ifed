package org.jetbrains.ifed.meter.core

import org.slf4j.LoggerFactory
import java.nio.file.Path

class StdoutMetricsBackend : MetricsBackend {
  private val log = LoggerFactory.getLogger(StdoutMetricsBackend::class.java)

  override fun push(project: String, runName: String, step: Long, slot: String, bundle: Path) {
    val envelope = ValidatingMetricsParser.parse(bundle)
    log.info(
      "logged {} scalars, {} histograms for run {} step {} slot {}",
      envelope.scalars.size, envelope.histograms.size, runName, step, slot,
    )
  }

  override fun finish(project: String, runName: String) {
    log.info("finished run {}", runName)
  }
}
