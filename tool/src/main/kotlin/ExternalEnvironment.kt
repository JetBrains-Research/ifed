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

  override lateinit var driver: DriverApi
    private set

  override fun start() {
    driver = AuthenticatingDriver(DriverClient(driverAddr))
    log.info("External environment connected: $driverAddr")
  }

  override fun close() {}
}
