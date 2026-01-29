package org.jetbrains.ifed.tool

import org.jetbrains.ifed.driver.client.DriverClient
import org.slf4j.LoggerFactory

class ExternalEnvironment(
  private val driverAddr: String,
  override val wait: Boolean
) : RunEnvironment {
  companion object {
    private val log = LoggerFactory.getLogger(ExternalEnvironment::class.java)
  }

  override val driver = DriverClient(driverAddr)

  override fun start() {
    log.info("External environment connected: $driverAddr")
  }

  override fun close() {}
}
