package org.jetbrains.ifed.tool

import org.jetbrains.ifed.driver.api.http.DriverApi
import org.jetbrains.ifed.driver.client.DriverClient
import org.slf4j.LoggerFactory

class ExternalEnvironment(
  private val driverAddr: String,
  override val wait: Boolean
) : RunEnvironment {
  companion object {
    private val log = LoggerFactory.getLogger(ExternalEnvironment::class.java)
  }

  override val driver: DriverApi = AuthenticatingDriver(DriverClient(driverAddr), driverAddr)

  override val name = driverAddr

  override fun start() {
    log.info("External environment connected: driver=$driverAddr")
  }

  override fun close() {}
}
